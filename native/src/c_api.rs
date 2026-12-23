//! C-ABI entry points for Java 22+ FFM (Project Panama) downcalls.
//!
//! # Safety Contract
//! All exported `resvg4j_*` functions expect callers to supply valid, non-dangling pointers
//! for non-null arguments (with readable slices not exceeding `isize::MAX`) and valid live
//! opaque handles produced by `resvg4j_create_options` or `resvg4j_parse_svg`. Buffers returned
//! via `ResvgBuffer` must be freed via `resvg4j_buffer_free`, and error messages via
//! `resvg4j_string_free`.

#![allow(clippy::too_many_arguments, clippy::missing_safety_doc)]

use std::ffi::{c_char, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::slice;

use crate::error::NativeError;
use crate::options::{NativeOptions, DEFAULT_MAX_INPUT_BYTES};
use crate::render::NativeDocument;

pub const RESVG_OK: i32 = 0;
pub const RESVG_ERR: i32 = -1;

/// Owned byte buffer returned across the C-ABI boundary.
///
/// Must be released via [`resvg4j_buffer_free`] with the exact `data`, `len`, and `cap` fields.
#[repr(C)]
#[derive(Debug, Default, Clone, Copy)]
pub struct ResvgBuffer {
    pub data: *mut u8,
    pub len: u64,
    pub cap: u64,
}

impl ResvgBuffer {
    fn from_vec(mut vec: Vec<u8>) -> Self {
        let data = vec.as_mut_ptr();
        let len = vec.len() as u64;
        let cap = vec.capacity() as u64;
        std::mem::forget(vec);
        Self { data, len, cap }
    }
}

fn panic_payload_to_string(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_owned()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown Rust panic".to_owned()
    }
}

fn write_error(out_err_code: *mut i32, out_err_msg: *mut *mut c_char, err: NativeError) {
    if !out_err_code.is_null() {
        unsafe {
            *out_err_code = err.code as i32;
        }
    }
    if !out_err_msg.is_null() {
        let sanitized = err.message.replace('\0', " ");
        let cstr = CString::new(sanitized)
            .unwrap_or_else(|_| CString::new("Native error").expect("static CString"));
        unsafe {
            *out_err_msg = cstr.into_raw();
        }
    }
}

fn clear_error(out_err_code: *mut i32, out_err_msg: *mut *mut c_char) {
    if !out_err_code.is_null() {
        unsafe {
            *out_err_code = 0;
        }
    }
    if !out_err_msg.is_null() {
        unsafe {
            *out_err_msg = ptr::null_mut();
        }
    }
}

fn run_guarded<F>(out_err_code: *mut i32, out_err_msg: *mut *mut c_char, f: F) -> i32
where
    F: FnOnce() -> Result<(), NativeError>,
{
    clear_error(out_err_code, out_err_msg);
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(())) => RESVG_OK,
        Ok(Err(err)) => {
            write_error(out_err_code, out_err_msg, err);
            RESVG_ERR
        }
        Err(payload) => {
            let msg = format!("Rust panic: {}", panic_payload_to_string(payload));
            write_error(out_err_code, out_err_msg, NativeError::internal_error(msg));
            RESVG_ERR
        }
    }
}

unsafe fn read_cstr_opt(ptr: *const c_char) -> Result<Option<String>, NativeError> {
    if ptr.is_null() {
        return Ok(None);
    }
    let s = CStr::from_ptr(ptr)
        .to_str()
        .map_err(|e| NativeError::invalid_options(format!("Invalid UTF-8 string: {e}")))?;
    Ok(Some(s.to_owned()))
}

unsafe fn read_cstr_required(ptr: *const c_char, name: &str) -> Result<String, NativeError> {
    read_cstr_opt(ptr)?
        .ok_or_else(|| NativeError::invalid_options(format!("{name} must not be null")))
}

unsafe fn read_bytes<'a>(
    ptr: *const u8,
    len: u64,
    name: &str,
) -> Result<&'a [u8], NativeError> {
    if ptr.is_null() || len == 0 {
        return Err(NativeError::invalid_options(format!(
            "{name} must not be null or empty"
        )));
    }
    if len > isize::MAX as u64 {
        return Err(NativeError::invalid_options(format!(
            "{name} length exceeds isize::MAX"
        )));
    }
    let len_usize = usize::try_from(len)
        .map_err(|_| NativeError::invalid_options(format!("{name} length overflows usize")))?;
    Ok(slice::from_raw_parts(ptr, len_usize))
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_create_options(
    dpi: f32,
    default_font_family: *const c_char,
    load_system_fonts: u8,
    max_input_bytes: u64,
    max_image_dimension: i32,
    max_image_pixels: i64,
    out_handle: *mut i64,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if out_handle.is_null() {
            return Err(NativeError::invalid_options("out_handle must not be null"));
        }
        let family = unsafe { read_cstr_opt(default_font_family)? };
        let limit = if max_input_bytes == 0 {
            DEFAULT_MAX_INPUT_BYTES
        } else {
            usize::try_from(max_input_bytes).map_err(|_| {
                NativeError::invalid_options("max_input_bytes overflows usize")
            })?
        };
        let opts = NativeOptions::new(
            dpi,
            family,
            load_system_fonts != 0,
            limit,
            max_image_dimension,
            max_image_pixels,
        )?;
        unsafe {
            *out_handle = Box::into_raw(Box::new(opts)) as i64;
        }
        Ok(())
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_load_font_data(
    options_handle: i64,
    data: *const u8,
    len: u64,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        if data.is_null() || len == 0 {
            return Err(NativeError::font_load_failed("Font data must not be empty"));
        }
        let bytes = unsafe { read_bytes(data, len, "fontData")? }.to_vec();
        let opts = unsafe { &mut *(options_handle as *mut NativeOptions) };
        opts.load_font_data(bytes)
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_load_font_file(
    options_handle: i64,
    font_path: *const c_char,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        let path = unsafe { read_cstr_required(font_path, "fontPath")? };
        let opts = unsafe { &mut *(options_handle as *mut NativeOptions) };
        opts.load_font_file(&path)
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_load_fonts_dir(
    options_handle: i64,
    dir_path: *const c_char,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        let path = unsafe { read_cstr_required(dir_path, "dirPath")? };
        let opts = unsafe { &mut *(options_handle as *mut NativeOptions) };
        opts.load_fonts_dir(&path)
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_destroy_options(options_handle: i64) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if options_handle != 0 {
            unsafe {
                drop(Box::from_raw(options_handle as *mut NativeOptions));
            }
        }
    }));
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_parse_svg(
    options_handle: i64,
    svg_data: *const u8,
    svg_len: u64,
    out_doc_handle: *mut i64,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if options_handle == 0 {
            return Err(NativeError::invalid_options("Options handle is null/closed"));
        }
        if out_doc_handle.is_null() {
            return Err(NativeError::invalid_options("out_doc_handle must not be null"));
        }
        if svg_data.is_null() || svg_len == 0 {
            return Err(NativeError::invalid_svg("SVG data must not be empty"));
        }
        let bytes = unsafe { read_bytes(svg_data, svg_len, "svgData")? };
        let opts = unsafe { &*(options_handle as *const NativeOptions) };
        let doc = NativeDocument::parse(opts, bytes)?;
        unsafe {
            *out_doc_handle = Box::into_raw(Box::new(doc)) as i64;
        }
        Ok(())
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_get_document_width(
    doc_handle: i64,
    out_width: *mut f32,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        if out_width.is_null() {
            return Err(NativeError::invalid_options("out_width must not be null"));
        }
        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        unsafe {
            *out_width = doc.width();
        }
        Ok(())
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_get_document_height(
    doc_handle: i64,
    out_height: *mut f32,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        if out_height.is_null() {
            return Err(NativeError::invalid_options("out_height must not be null"));
        }
        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        unsafe {
            *out_height = doc.height();
        }
        Ok(())
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_destroy_document(doc_handle: i64) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if doc_handle != 0 {
            unsafe {
                drop(Box::from_raw(doc_handle as *mut NativeDocument));
            }
        }
    }));
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_render_to_png(
    doc_handle: i64,
    fit_type: i32,
    fit_value: f64,
    background_argb: i32,
    max_dimension: i32,
    max_pixels: i64,
    out_buf: *mut ResvgBuffer,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        if out_buf.is_null() {
            return Err(NativeError::invalid_options("out_buf must not be null"));
        }
        let doc = unsafe { &*(doc_handle as *const NativeDocument) };
        let png = doc.render_to_png(
            fit_type,
            fit_value,
            background_argb,
            max_dimension,
            max_pixels,
        )?;
        unsafe {
            *out_buf = ResvgBuffer::from_vec(png);
        }
        Ok(())
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_render_to_rgba(
    doc_handle: i64,
    fit_type: i32,
    fit_value: f64,
    background_argb: i32,
    max_dimension: i32,
    max_pixels: i64,
    out_buf: *mut ResvgBuffer,
    out_width: *mut u32,
    out_height: *mut u32,
    out_err_code: *mut i32,
    out_err_msg: *mut *mut c_char,
) -> i32 {
    run_guarded(out_err_code, out_err_msg, || {
        if doc_handle == 0 {
            return Err(NativeError::invalid_options("Document handle is null/closed"));
        }
        if out_buf.is_null() || out_width.is_null() || out_height.is_null() {
            return Err(NativeError::invalid_options(
                "out_buf, out_width, and out_height must not be null",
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
        unsafe {
            *out_buf = ResvgBuffer::from_vec(rgba);
            *out_width = width;
            *out_height = height;
        }
        Ok(())
    })
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_buffer_free(data: *mut u8, len: u64, cap: u64) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !data.is_null() && cap > 0 {
            if let (Ok(len_usize), Ok(cap_usize)) = (usize::try_from(len), usize::try_from(cap)) {
                unsafe {
                    drop(Vec::from_raw_parts(data, len_usize, cap_usize));
                }
            }
        }
    }));
}

#[no_mangle]
pub unsafe extern "C" fn resvg4j_string_free(ptr: *mut c_char) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !ptr.is_null() {
            unsafe {
                drop(CString::from_raw(ptr));
            }
        }
    }));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::error::ErrorCode;
    use crate::render::{DEFAULT_MAX_IMAGE_PIXELS, FIT_WIDTH};

    #[test]
    fn c_api_roundtrip_render_and_error_handling() {
        unsafe {
            let mut opts_handle: i64 = 0;
            let mut err_code: i32 = 0;
            let mut err_msg: *mut c_char = ptr::null_mut();

            assert_eq!(
                resvg4j_create_options(
                    96.0,
                    ptr::null(),
                    0,
                    0,
                    16_384,
                    DEFAULT_MAX_IMAGE_PIXELS as i64,
                    &mut opts_handle,
                    &mut err_code,
                    &mut err_msg
                ),
                RESVG_OK
            );
            assert_ne!(opts_handle, 0);
            assert!(err_msg.is_null());

            let svg = br##"<svg xmlns="http://www.w3.org/2000/svg" width="80" height="40">
                <rect x="0" y="0" width="80" height="40" fill="#00ff00"/>
            </svg>"##;

            let mut doc_handle: i64 = 0;
            assert_eq!(
                resvg4j_parse_svg(
                    opts_handle,
                    svg.as_ptr(),
                    svg.len() as u64,
                    &mut doc_handle,
                    &mut err_code,
                    &mut err_msg
                ),
                RESVG_OK
            );
            assert_ne!(doc_handle, 0);

            let mut w: f32 = 0.0;
            let mut h: f32 = 0.0;
            assert_eq!(
                resvg4j_get_document_width(doc_handle, &mut w, &mut err_code, &mut err_msg),
                RESVG_OK
            );
            assert_eq!(
                resvg4j_get_document_height(doc_handle, &mut h, &mut err_code, &mut err_msg),
                RESVG_OK
            );
            assert_eq!((w, h), (80.0, 40.0));

            let mut buf = ResvgBuffer::default();
            assert_eq!(
                resvg4j_render_to_png(
                    doc_handle,
                    FIT_WIDTH,
                    160.0,
                    0,
                    16_384,
                    DEFAULT_MAX_IMAGE_PIXELS as i64,
                    &mut buf,
                    &mut err_code,
                    &mut err_msg
                ),
                RESVG_OK
            );
            assert!(!buf.data.is_null());
            assert!(buf.len > 32);
            resvg4j_buffer_free(buf.data, buf.len, buf.cap);

            let mut rgba_buf = ResvgBuffer::default();
            let mut out_w: u32 = 0;
            let mut out_h: u32 = 0;
            assert_eq!(
                resvg4j_render_to_rgba(
                    doc_handle,
                    FIT_WIDTH,
                    160.0,
                    0,
                    16_384,
                    DEFAULT_MAX_IMAGE_PIXELS as i64,
                    &mut rgba_buf,
                    &mut out_w,
                    &mut out_h,
                    &mut err_code,
                    &mut err_msg
                ),
                RESVG_OK
            );
            assert_eq!((out_w, out_h), (160, 80));
            assert_eq!(rgba_buf.len, 160 * 80 * 4);
            resvg4j_buffer_free(rgba_buf.data, rgba_buf.len, rgba_buf.cap);

            // Error case: malformed SVG
            let bad = b"<svg><broken";
            let mut bad_doc: i64 = 0;
            assert_eq!(
                resvg4j_parse_svg(
                    opts_handle,
                    bad.as_ptr(),
                    bad.len() as u64,
                    &mut bad_doc,
                    &mut err_code,
                    &mut err_msg
                ),
                RESVG_ERR
            );
            assert_eq!(err_code, ErrorCode::InvalidSvg as i32);
            assert!(!err_msg.is_null());
            resvg4j_string_free(err_msg);

            resvg4j_destroy_document(doc_handle);
            resvg4j_destroy_options(opts_handle);
        }
    }
}
