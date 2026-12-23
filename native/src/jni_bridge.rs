//! JNI entry points for Java 17+ baseline compatibility.
//!
//! # Safety Contract
//! All exported `Java_dev_rsgo_resvg4j_JniNativeMethods_*` functions are invoked exclusively by
//! package-private `dev.rsgo.resvg4j.JniNativeMethods` under Java-side lifecycle locks.

#![allow(clippy::too_many_arguments, clippy::missing_safety_doc)]

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;

use jni::objects::{JByteArray, JClass, JIntArray, JString, JThrowable, JValue};
use jni::sys::{jboolean, jbyteArray, jdouble, jfloat, jint, jlong, JNI_TRUE};
use jni::JNIEnv;

use crate::error::NativeError;
use crate::options::{NativeOptions, DEFAULT_MAX_INPUT_BYTES};
use crate::render::{NativeDocument, MAX_JAVA_BYTE_ARRAY_LEN};

const RESVG_EXCEPTION_CLASS: &str = "dev/rsgo/resvg4j/ResvgException";

fn panic_payload_to_string(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_owned()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown Rust panic".to_owned()
    }
}

fn throw_resvg_exception(env: &mut JNIEnv, err: NativeError) {
    // Preserve any pending JVM exception (e.g. OutOfMemoryError / VirtualMachineError) intact.
    if env.exception_check().unwrap_or(false) {
        return;
    }

    let thrown = (|| -> jni::errors::Result<()> {
        let jmsg = env.new_string(&err.message)?;
        let exc = env
            .call_static_method(
                RESVG_EXCEPTION_CLASS,
                "fromNativeCode",
                "(ILjava/lang/String;)Ldev/rsgo/resvg4j/ResvgException;",
                &[JValue::Int(err.code as jint), JValue::Object(&jmsg)],
            )?
            .l()?;
        env.throw(JThrowable::from(exc))
    })();

    if thrown.is_err() && !env.exception_check().unwrap_or(false) {
        let _ = env.throw_new("java/lang/RuntimeException", &err.message);
    }
}

/// Runs a fallible JNI operation inside `catch_unwind` so Rust panics never unwind across FFI.
fn run_guarded<T, F>(env: &mut JNIEnv, default_val: T, f: F) -> T
where
    F: FnOnce(&mut JNIEnv) -> Result<T, NativeError>,
{
    match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(val)) => val,
        Ok(Err(err)) => {
            throw_resvg_exception(env, err);
            default_val
        }
        Err(payload) => {
            let msg = format!("Rust panic: {}", panic_payload_to_string(payload));
            throw_resvg_exception(env, NativeError::internal_error(msg));
            default_val
        }
    }
}

fn read_jstring_opt(env: &mut JNIEnv, s: &JString) -> Result<Option<String>, NativeError> {
    if s.is_null() {
        return Ok(None);
    }
    let jstr = env
        .get_string(s)
        .map_err(|e| NativeError::internal_error(format!("Failed to read Java String: {e}")))?;
    Ok(Some(jstr.into()))
}

fn read_jstring_required(
    env: &mut JNIEnv,
    s: &JString,
    name: &str,
) -> Result<String, NativeError> {
    read_jstring_opt(env, s)?
        .ok_or_else(|| NativeError::invalid_options(format!("{name} must not be null")))
}

fn read_jbyte_array(env: &JNIEnv, arr: &JByteArray, name: &str) -> Result<Vec<u8>, NativeError> {
    if arr.is_null() {
        return Err(NativeError::invalid_options(format!(
            "{name} must not be null"
        )));
    }
    env.convert_byte_array(arr)
        .map_err(|e| NativeError::internal_error(format!("Failed to read byte[] '{name}': {e}")))
}

fn to_jbyte_array(env: &JNIEnv, slice: &[u8], label: &str) -> Result<jbyteArray, NativeError> {
    if slice.len() > MAX_JAVA_BYTE_ARRAY_LEN {
        return Err(NativeError::render_failed(format!(
            "{label} output size ({} bytes) exceeds maximum Java byte[] capacity ({MAX_JAVA_BYTE_ARRAY_LEN})",
            slice.len()
        )));
    }
    let arr = env.byte_array_from_slice(slice).map_err(|e| {
        NativeError::internal_error(format!("Failed to allocate Java byte[] for {label}: {e}"))
    })?;
    Ok(arr.into_raw())
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeCreateOptions<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    dpi: jfloat,
    default_font_family: JString<'local>,
    load_system_fonts: jboolean,
    max_input_bytes: jint,
    max_image_dimension: jint,
    max_image_pixels: jlong,
) -> jlong {
    run_guarded(&mut env, 0, |env| {
        let family = read_jstring_opt(env, &default_font_family)?;
        let limit = if max_input_bytes <= 0 {
            DEFAULT_MAX_INPUT_BYTES
        } else {
            max_input_bytes as usize
        };
        let opts = NativeOptions::new(
            dpi,
            family,
            load_system_fonts == JNI_TRUE,
            limit,
            max_image_dimension,
            max_image_pixels,
        )?;
        Ok(Box::into_raw(Box::new(opts)) as jlong)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeLoadFontData<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    options_handle: jlong,
    font_data: JByteArray<'local>,
) {
    run_guarded(&mut env, (), |env| {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        let data = read_jbyte_array(env, &font_data, "fontData")?;
        // Safety: Called exclusively during ResvgRenderer.Builder.build() before publishing handle.
        let opts = unsafe { &mut *(options_handle as *mut NativeOptions) };
        opts.load_font_data(data)
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeLoadFontFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    options_handle: jlong,
    font_path: JString<'local>,
) {
    run_guarded(&mut env, (), |env| {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        let path = read_jstring_required(env, &font_path, "fontPath")?;
        // Safety: Called exclusively during ResvgRenderer.Builder.build() before publishing handle.
        let opts = unsafe { &mut *(options_handle as *mut NativeOptions) };
        opts.load_font_file(&path)
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeLoadFontsDir<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    options_handle: jlong,
    dir_path: JString<'local>,
) {
    run_guarded(&mut env, (), |env| {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        let path = read_jstring_required(env, &dir_path, "dirPath")?;
        // Safety: Called exclusively during ResvgRenderer.Builder.build() before publishing handle.
        let opts = unsafe { &mut *(options_handle as *mut NativeOptions) };
        opts.load_fonts_dir(&path)
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeDestroyOptions<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    options_handle: jlong,
) {
    run_guarded(&mut env, (), |_env| {
        if options_handle != 0 {
            // Safety: Java ensures exactly-once destruction via AtomicLong.getAndSet(0) + WriteLock.
            unsafe {
                drop(Box::from_raw(options_handle as *mut NativeOptions));
            }
        }
        Ok(())
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeParseSvg<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    options_handle: jlong,
    svg_data: JByteArray<'local>,
) -> jlong {
    run_guarded(&mut env, 0, |env| {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        let data = read_jbyte_array(env, &svg_data, "svgData")?;
        // Safety: NativeOptions is Sync and immutable after build; Java holds read lock.
        let opts = unsafe { &*(options_handle as *const NativeOptions) };
        let doc = NativeDocument::parse(opts, &data)?;
        Ok(Box::into_raw(Box::new(doc)) as jlong)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeGetDocumentWidth<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    doc_handle: jlong,
) -> jfloat {
    run_guarded(&mut env, 0.0, |_env| {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        Ok(doc.width())
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeGetDocumentHeight<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    doc_handle: jlong,
) -> jfloat {
    run_guarded(&mut env, 0.0, |_env| {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        Ok(doc.height())
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeDestroyDocument<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    doc_handle: jlong,
) {
    run_guarded(&mut env, (), |_env| {
        if doc_handle != 0 {
            // Safety: Java ensures exactly-once destruction via AtomicLong.getAndSet(0) + WriteLock.
            unsafe {
                drop(Box::from_raw(doc_handle as *mut NativeDocument));
            }
        }
        Ok(())
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeRenderToPng<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    doc_handle: jlong,
    fit_type: jint,
    fit_value: jdouble,
    background_argb: jint,
    max_dimension: jint,
    max_pixels: jlong,
) -> jbyteArray {
    run_guarded(&mut env, ptr::null_mut(), |env| {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        let png = doc.render_to_png(
            fit_type,
            fit_value,
            background_argb,
            max_dimension,
            max_pixels,
        )?;
        to_jbyte_array(env, &png, "PNG")
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_rsgo_resvg4j_JniNativeMethods_nativeRenderToRgba<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    doc_handle: jlong,
    fit_type: jint,
    fit_value: jdouble,
    background_argb: jint,
    max_dimension: jint,
    max_pixels: jlong,
    out_dimensions: JIntArray<'local>,
) -> jbyteArray {
    run_guarded(&mut env, ptr::null_mut(), |env| {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        if out_dimensions.is_null() {
            return Err(NativeError::invalid_options(
                "outDimensions must not be null",
            ));
        }
        let out_len = env.get_array_length(&out_dimensions).map_err(|e| {
            NativeError::internal_error(format!("Failed to inspect outDimensions: {e}"))
        })?;
        if out_len < 2 {
            return Err(NativeError::invalid_options(
                "outDimensions must have length >= 2",
            ));
        }

        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        let (rgba, width, height) = doc.render_to_rgba(
            fit_type,
            fit_value,
            background_argb,
            max_dimension,
            max_pixels,
        )?;

        env.set_int_array_region(&out_dimensions, 0, &[width as jint, height as jint])
            .map_err(|e| {
                NativeError::internal_error(format!("Failed to write outDimensions: {e}"))
            })?;

        to_jbyte_array(env, &rgba, "RGBA")
    })
}
