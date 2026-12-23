use std::cell::RefCell;
use std::collections::HashSet;
use std::io::Cursor;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use resvg::usvg;

use crate::error::NativeError;
use crate::render::{
    decompress_svgz_bounded, DEFAULT_MAX_DIMENSION, DEFAULT_MAX_IMAGE_PIXELS,
    MAX_ALLOWED_IMAGE_PIXELS,
};

/// Default maximum raw or decompressed SVG/SVGZ input size in bytes (32 MiB).
pub const DEFAULT_MAX_INPUT_BYTES: usize = 32 * 1024 * 1024;

/// Maximum nesting depth for embedded `<image href="data:image/svg+xml,...">` sub-documents.
/// Prevents native stack overflow (`SIGABRT`) from deeply nested self-referencing SVG payloads.
pub const MAX_NESTED_SVG_DEPTH: usize = 4;

/// Maximum total number of nested SVG sub-trees parsed within a single top-level document.
/// Prevents exponential billion-laughs tree & sub-pixmap amplification.
pub const MAX_NESTED_SVG_TREES: usize = 32;

/// Per-parse resource budget stored in a thread-local guard for the duration of a single
/// `NativeDocument::parse` invocation.
#[derive(Debug)]
struct ParseBudget {
    remaining_embedded_bytes: usize,
    max_image_dimension: u32,
    remaining_embedded_pixels: u64,
    depth: usize,
    nested_svg_trees: usize,
}

thread_local! {
    static ACTIVE_PARSE_BUDGET: RefCell<Option<ParseBudget>> = const { RefCell::new(None) };
}

/// RAII guard that installs a fresh [`ParseBudget`] for the current thread's `parse()` call
/// and restores any outer state on drop (including during unwind).
pub(crate) struct ParseBudgetGuard {
    previous: Option<ParseBudget>,
}

impl ParseBudgetGuard {
    pub(crate) fn enter(options: &NativeOptions) -> Self {
        let budget = ParseBudget {
            remaining_embedded_bytes: options.max_input_bytes,
            max_image_dimension: options.max_image_dimension,
            remaining_embedded_pixels: options.max_image_pixels,
            depth: 0,
            nested_svg_trees: 0,
        };
        let previous = ACTIVE_PARSE_BUDGET.with(|cell| cell.borrow_mut().replace(budget));
        Self { previous }
    }
}

impl Drop for ParseBudgetGuard {
    fn drop(&mut self) {
        let prev = self.previous.take();
        ACTIVE_PARSE_BUDGET.with(|cell| {
            *cell.borrow_mut() = prev;
        });
    }
}

/// RAII guard that decrements the active nested SVG recursion depth when a nested parse exits.
struct DepthGuard;

impl Drop for DepthGuard {
    fn drop(&mut self) {
        ACTIVE_PARSE_BUDGET.with(|cell| {
            if let Some(budget) = cell.borrow_mut().as_mut() {
                budget.depth = budget.depth.saturating_sub(1);
            }
        });
    }
}

/// Immutable-after-construction wrapper around `usvg::Options<'static>`.
///
/// Mutated exclusively during `ResvgRenderer.Builder.build()`, then shared read-only
/// across threads for concurrent `parse_svg` calls.
#[derive(Debug)]
pub struct NativeOptions {
    pub(crate) inner: usvg::Options<'static>,
    pub(crate) max_input_bytes: usize,
    pub(crate) max_image_dimension: u32,
    pub(crate) max_image_pixels: u64,
}

// Compile-time guarantee that NativeOptions can be safely shared across JVM threads.
const _: fn() = || {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<NativeOptions>();
};

impl NativeOptions {
    pub fn new(
        dpi: f32,
        default_font_family: Option<String>,
        load_system_fonts: bool,
        max_input_bytes: usize,
        max_image_dimension: i32,
        max_image_pixels: i64,
    ) -> Result<Self, NativeError> {
        if !dpi.is_finite() || dpi <= 0.0 {
            return Err(NativeError::invalid_options(format!(
                "dpi must be finite and > 0, got {dpi}"
            )));
        }

        let effective_max_input = if max_input_bytes == 0 {
            DEFAULT_MAX_INPUT_BYTES
        } else {
            max_input_bytes
        };

        let effective_max_dim = if max_image_dimension <= 0 {
            DEFAULT_MAX_DIMENSION
        } else {
            max_image_dimension as u32
        };

        let effective_max_pixels = if max_image_pixels <= 0 {
            DEFAULT_MAX_IMAGE_PIXELS
        } else {
            (max_image_pixels as u64).min(MAX_ALLOWED_IMAGE_PIXELS)
        };

        let mut inner = usvg::Options {
            dpi,
            image_href_resolver: safe_image_href_resolver(
                effective_max_input,
                effective_max_dim,
                effective_max_pixels,
            ),
            ..usvg::Options::default()
        };

        if let Some(family) = default_font_family {
            if !family.trim().is_empty() {
                inner.font_family = family;
            }
        }

        if load_system_fonts {
            inner.fontdb_mut().load_system_fonts();
        }

        Ok(Self {
            inner,
            max_input_bytes: effective_max_input,
            max_image_dimension: effective_max_dim,
            max_image_pixels: effective_max_pixels,
        })
    }

    pub fn load_font_data(&mut self, data: Vec<u8>) -> Result<(), NativeError> {
        if data.is_empty() {
            return Err(NativeError::font_load_failed("Font data must not be empty"));
        }

        let db = self.inner.fontdb_mut();
        let before = db.len();
        db.load_font_data(data);
        if db.len() <= before {
            return Err(NativeError::font_load_failed(
                "No valid font faces found in provided font data",
            ));
        }

        Ok(())
    }

    pub fn load_font_file(&mut self, path: &str) -> Result<(), NativeError> {
        let p = Path::new(path);
        if !p.exists() {
            return Err(NativeError::font_load_failed(format!(
                "Font file does not exist: {path}"
            )));
        }
        if !p.is_file() {
            return Err(NativeError::font_load_failed(format!(
                "Font path is not a regular file: {path}"
            )));
        }

        let db = self.inner.fontdb_mut();
        let before = db.len();
        db.load_font_file(p).map_err(|e| {
            NativeError::font_load_failed(format!("Failed to read font file '{path}': {e}"))
        })?;
        if db.len() <= before {
            return Err(NativeError::font_load_failed(format!(
                "No valid font faces found in font file '{path}'"
            )));
        }

        Ok(())
    }

    pub fn load_fonts_dir(&mut self, dir: &str) -> Result<(), NativeError> {
        let p = Path::new(dir);
        if !p.exists() {
            return Err(NativeError::font_load_failed(format!(
                "Fonts directory does not exist: {dir}"
            )));
        }
        if !p.is_dir() {
            return Err(NativeError::font_load_failed(format!(
                "Fonts path is not a directory: {dir}"
            )));
        }

        // Collect canonical paths of already-loaded file fonts so pre-loaded symlink targets
        // (which fontdb skips as duplicates) are not misclassified as failed candidates.
        let mut already_loaded_files = HashSet::new();
        for face in self.inner.fontdb.faces() {
            let source_path = match &face.source {
                usvg::fontdb::Source::Binary(_) => continue,
                usvg::fontdb::Source::File(path) => path,
                usvg::fontdb::Source::SharedFile(path, _) => path,
            };
            already_loaded_files.insert(source_path.clone());
            if let Ok(canon) = std::fs::canonicalize(source_path) {
                already_loaded_files.insert(canon);
            }
        }

        let new_candidate_files = count_new_candidate_font_files(p, &already_loaded_files)?;
        let db = self.inner.fontdb_mut();
        let before = db.len();
        db.load_fonts_dir(p);

        if new_candidate_files > 0 && db.len() <= before {
            return Err(NativeError::font_load_failed(format!(
                "No valid font faces found in {new_candidate_files} candidate font file(s) under '{dir}'"
            )));
        }

        Ok(())
    }
}

/// Builds an `ImageHrefResolver` that:
/// 1. Completely disables local filesystem reads (`resolve_string` always returns `None`),
///    preventing untrusted SVGs from exfiltrating host images via `<image href="...">` or `<feImage>`.
/// 2. Validates embedded `data:` URI raster images using the exact same decoder crates (`zune-jpeg`,
///    `png`, `gif`, `image-webp`) that `resvg` invokes at render time—eliminating parser differentials—
///    and enforces per-document cumulative byte and pixel budgets aligned with `NativeOptions`.
/// 3. Enforces strict recursion depth (`MAX_NESTED_SVG_DEPTH`), total sub-tree count
///    (`MAX_NESTED_SVG_TREES`), and bounded SVGZ decompression on nested `data:image/svg+xml` images.
fn safe_image_href_resolver(
    fallback_max_bytes: usize,
    fallback_max_dim: u32,
    fallback_max_pixels: u64,
) -> usvg::ImageHrefResolver<'static> {
    usvg::ImageHrefResolver {
        resolve_data: Box::new(move |mime: &str, data: Arc<Vec<u8>>, opts: &usvg::Options| {
            if data.is_empty() {
                return None;
            }
            if !consume_embedded_bytes(data.len(), fallback_max_bytes) {
                return None;
            }

            match mime {
                "image/jpg" | "image/jpeg" => validate_raster(
                    usvg::ImageKind::JPEG(data),
                    fallback_max_dim,
                    fallback_max_pixels,
                ),
                "image/png" => validate_raster(
                    usvg::ImageKind::PNG(data),
                    fallback_max_dim,
                    fallback_max_pixels,
                ),
                "image/gif" => validate_raster(
                    usvg::ImageKind::GIF(data),
                    fallback_max_dim,
                    fallback_max_pixels,
                ),
                "image/webp" => validate_raster(
                    usvg::ImageKind::WEBP(data),
                    fallback_max_dim,
                    fallback_max_pixels,
                ),
                "image/svg+xml" => parse_nested_svg_bounded(&data, opts, fallback_max_bytes),
                "text/plain" => {
                    if let Some(kind) = detect_raster_by_magic(data.clone()) {
                        validate_raster(kind, fallback_max_dim, fallback_max_pixels)
                    } else {
                        parse_nested_svg_bounded(&data, opts, fallback_max_bytes)
                    }
                }
                _ => None,
            }
        }),
        resolve_string: Box::new(|_href: &str, _opts: &usvg::Options| None),
    }
}

fn consume_embedded_bytes(len: usize, fallback_max_bytes: usize) -> bool {
    ACTIVE_PARSE_BUDGET.with(|cell| {
        let mut guard = cell.borrow_mut();
        if let Some(budget) = guard.as_mut() {
            if len > budget.remaining_embedded_bytes {
                return false;
            }
            budget.remaining_embedded_bytes -= len;
            true
        } else {
            len <= fallback_max_bytes
        }
    })
}

fn remaining_embedded_bytes(fallback_max_bytes: usize) -> usize {
    ACTIVE_PARSE_BUDGET.with(|cell| {
        cell.borrow()
            .as_ref()
            .map(|b| b.remaining_embedded_bytes)
            .unwrap_or(fallback_max_bytes)
    })
}

fn validate_raster(
    kind: usvg::ImageKind,
    fallback_max_dim: u32,
    fallback_max_pixels: u64,
) -> Option<usvg::ImageKind> {
    let max_dim = ACTIVE_PARSE_BUDGET.with(|cell| {
        cell.borrow()
            .as_ref()
            .map(|b| b.max_image_dimension)
            .unwrap_or(fallback_max_dim)
    });

    let (w, h) = read_raster_dimensions_authoritative(&kind, max_dim)?;
    if w == 0 || h == 0 || w > max_dim || h > max_dim {
        return None;
    }

    let pixels = (w as u64).checked_mul(h as u64)?;
    let allowed = ACTIVE_PARSE_BUDGET.with(|cell| {
        let mut guard = cell.borrow_mut();
        if let Some(budget) = guard.as_mut() {
            if pixels > budget.remaining_embedded_pixels {
                return false;
            }
            budget.remaining_embedded_pixels -= pixels;
            true
        } else {
            pixels <= fallback_max_pixels
        }
    });

    if !allowed {
        return None;
    }
    Some(kind)
}

/// Reads raster image dimensions using the exact decoder crates that `resvg` invokes during
/// rendering (`zune-jpeg`, `png`, `gif`, `image-webp`), preventing parser-differential bypasses.
fn read_raster_dimensions_authoritative(
    kind: &usvg::ImageKind,
    max_dim: u32,
) -> Option<(u32, u32)> {
    match kind {
        usvg::ImageKind::JPEG(data) => {
            use zune_jpeg::zune_core::colorspace::ColorSpace;
            use zune_jpeg::zune_core::options::DecoderOptions;

            let max_dim_usize = usize::try_from(max_dim).unwrap_or(usize::MAX);
            let options = DecoderOptions::default()
                .jpeg_set_out_colorspace(ColorSpace::RGBA)
                .set_max_width(max_dim_usize)
                .set_max_height(max_dim_usize);
            let mut decoder =
                zune_jpeg::JpegDecoder::new_with_options(Cursor::new(data.as_slice()), options);
            decoder.decode_headers().ok()?;
            let info = decoder.info()?;
            let w = u32::from(info.width);
            let h = u32::from(info.height);
            if w == 0 || h == 0 {
                return None;
            }
            Some((w, h))
        }
        usvg::ImageKind::PNG(data) => {
            let decoder = png::Decoder::new(Cursor::new(data.as_slice()));
            let reader = decoder.read_info().ok()?;
            let info = reader.info();
            Some((info.width, info.height))
        }
        usvg::ImageKind::GIF(data) => {
            let mut opts = gif::DecodeOptions::new();
            opts.set_color_output(gif::ColorOutput::RGBA);
            let mut decoder = opts.read_info(data.as_slice()).ok()?;
            let screen_w = u32::from(decoder.width());
            let screen_h = u32::from(decoder.height());
            // Inspect first frame header without decoding pixel data, matching resvg's decode_gif.
            let frame = decoder.next_frame_info().ok()??;
            let frame_w = u32::from(frame.width);
            let frame_h = u32::from(frame.height);
            if frame_w == 0 || frame_h == 0 {
                return None;
            }
            Some((screen_w.max(frame_w), screen_h.max(frame_h)))
        }
        usvg::ImageKind::WEBP(data) => {
            let decoder = image_webp::WebPDecoder::new(Cursor::new(data.as_slice())).ok()?;
            Some(decoder.dimensions())
        }
        usvg::ImageKind::SVG(_) => None,
    }
}

fn detect_raster_by_magic(data: Arc<Vec<u8>>) -> Option<usvg::ImageKind> {
    let b = data.as_slice();
    if b.len() >= 8 && b.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]) {
        return Some(usvg::ImageKind::PNG(data));
    }
    if b.len() >= 3 && b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF {
        return Some(usvg::ImageKind::JPEG(data));
    }
    if b.len() >= 6 && (b.starts_with(b"GIF87a") || b.starts_with(b"GIF89a")) {
        return Some(usvg::ImageKind::GIF(data));
    }
    if b.len() >= 12 && b.starts_with(b"RIFF") && &b[8..12] == b"WEBP" {
        return Some(usvg::ImageKind::WEBP(data));
    }
    None
}

fn parse_nested_svg_bounded(
    data: &[u8],
    opts: &usvg::Options,
    fallback_max_bytes: usize,
) -> Option<usvg::ImageKind> {
    // Atomically check and reserve recursion depth + nested sub-tree slot BEFORE doing work.
    let entered = ACTIVE_PARSE_BUDGET.with(|cell| {
        let mut guard = cell.borrow_mut();
        if let Some(budget) = guard.as_mut() {
            if budget.depth >= MAX_NESTED_SVG_DEPTH
                || budget.nested_svg_trees >= MAX_NESTED_SVG_TREES
            {
                return false;
            }
            budget.depth += 1;
            budget.nested_svg_trees += 1;
            true
        } else {
            // Outside an active NativeDocument::parse guard, disallow unbounded nested SVG recursion.
            false
        }
    });

    if !entered {
        return None;
    }
    let _depth_guard = DepthGuard;

    let owned;
    let plain_bytes: &[u8] = if data.starts_with(&[0x1f, 0x8b]) {
        let max_decompressed = remaining_embedded_bytes(fallback_max_bytes);
        owned = decompress_svgz_bounded(data, max_decompressed).ok()?;
        if !consume_embedded_bytes(owned.len(), fallback_max_bytes) {
            return None;
        }
        &owned
    } else {
        data
    };

    // Ensure plain UTF-8 bytes are passed so usvg::Tree::from_data_nested never runs unbounded gzip.
    if plain_bytes.starts_with(&[0x1f, 0x8b]) || std::str::from_utf8(plain_bytes).is_err() {
        return None;
    }

    usvg::Tree::from_data_nested(plain_bytes, opts)
        .ok()
        .map(usvg::ImageKind::SVG)
}

fn count_new_candidate_font_files(
    dir: &Path,
    already_loaded_files: &HashSet<PathBuf>,
) -> Result<usize, NativeError> {
    // Top-level directory must be readable.
    let root_entries = std::fs::read_dir(dir).map_err(|e| {
        NativeError::font_load_failed(format!(
            "Failed to read fonts directory '{}': {e}",
            dir.display()
        ))
    })?;

    let mut visited_dirs = HashSet::new();
    if let Ok(canon_root) = std::fs::canonicalize(dir) {
        visited_dirs.insert(canon_root);
    } else {
        visited_dirs.insert(dir.to_path_buf());
    }

    let mut count = 0usize;
    walk_font_entries(
        root_entries,
        already_loaded_files,
        &mut visited_dirs,
        &mut count,
    );
    Ok(count)
}

fn walk_font_entries(
    entries: std::fs::ReadDir,
    already_loaded_files: &HashSet<PathBuf>,
    visited_dirs: &mut HashSet<PathBuf>,
    count: &mut usize,
) {
    for entry in entries.flatten() {
        let path = entry.path();
        let file_type = match entry.file_type() {
            Ok(ft) => ft,
            Err(_) => continue,
        };

        let (resolved_path, is_dir, is_file) = if file_type.is_symlink() {
            let meta = match std::fs::metadata(&path) {
                Ok(m) => m,
                Err(_) => continue,
            };
            let canon = match std::fs::canonicalize(&path) {
                Ok(c) => c,
                Err(_) => continue,
            };
            (canon, meta.is_dir(), meta.is_file())
        } else {
            (path, file_type.is_dir(), file_type.is_file())
        };

        if is_dir {
            let dir_key = std::fs::canonicalize(&resolved_path).unwrap_or(resolved_path.clone());
            if !visited_dirs.insert(dir_key) {
                continue;
            }
            // Match fontdb::load_fonts_dir semantics: skip unreadable subdirectories instead of failing all.
            if let Ok(sub_entries) = std::fs::read_dir(&resolved_path) {
                walk_font_entries(sub_entries, already_loaded_files, visited_dirs, count);
            }
        } else if is_file && is_font_extension(&resolved_path) {
            let canon_file = std::fs::canonicalize(&resolved_path).ok();
            let already_loaded = already_loaded_files.contains(&resolved_path)
                || canon_file
                    .as_ref()
                    .is_some_and(|c| already_loaded_files.contains(c));
            if !already_loaded {
                *count = count.saturating_add(1);
            }
        }
    }
}

fn is_font_extension(path: &Path) -> bool {
    match path.extension().and_then(|e| e.to_str()) {
        Some(ext) => matches!(
            ext.to_ascii_lowercase().as_str(),
            "ttf" | "ttc" | "otf" | "otc"
        ),
        None => false,
    }
}
