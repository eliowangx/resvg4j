use std::io::Read;

use flate2::read::MultiGzDecoder;
use resvg::{tiny_skia, usvg};

use crate::error::NativeError;
use crate::options::{NativeOptions, ParseBudgetGuard};

pub const DEFAULT_MAX_DIMENSION: u32 = 16_384;

/// Maximum safe Java `byte[]` length (`Integer.MAX_VALUE - 8`).
pub const MAX_JAVA_BYTE_ARRAY_LEN: usize = (i32::MAX - 8) as usize;

/// Default maximum total output pixels (64 Mi pixels = 256 MiB RGBA).
pub const DEFAULT_MAX_IMAGE_PIXELS: u64 = 67_108_864;

/// Hard upper bound on output pixels that can fit in a Java `byte[]` RGBA buffer (`4 * pixels`).
pub const MAX_ALLOWED_IMAGE_PIXELS: u64 = (MAX_JAVA_BYTE_ARRAY_LEN as u64) / 4;

pub const FIT_ORIGINAL: i32 = 0;
pub const FIT_WIDTH: i32 = 1;
pub const FIT_HEIGHT: i32 = 2;
pub const FIT_SCALE: i32 = 3;

/// Decompresses single- or multi-member RFC 1952 gzip-encoded SVGZ data while enforcing a strict
/// upper bound on total decompressed output bytes.
pub(crate) fn decompress_svgz_bounded(
    data: &[u8],
    max_bytes: usize,
) -> Result<Vec<u8>, NativeError> {
    let mut decoder = MultiGzDecoder::new(data);
    let mut limited = (&mut decoder).take((max_bytes as u64).saturating_add(1));
    let mut out = Vec::with_capacity(data.len().saturating_mul(2).min(max_bytes.min(64 * 1024)));
    limited
        .read_to_end(&mut out)
        .map_err(|e| NativeError::invalid_svg(format!("Failed to decompress SVGZ data: {e}")))?;

    if out.len() > max_bytes {
        return Err(NativeError::invalid_svg(format!(
            "Decompressed SVGZ size exceeds maxInputBytes ({max_bytes} bytes)"
        )));
    }
    Ok(out)
}

/// Parsed, immutable SVG render tree (`usvg::Tree`).
///
/// Safe to share read-only across threads for concurrent rendering.
#[derive(Debug)]
pub struct NativeDocument {
    tree: usvg::Tree,
}

const _: fn() = || {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<NativeDocument>();
};

impl NativeDocument {
    pub fn parse(options: &NativeOptions, svg_data: &[u8]) -> Result<Self, NativeError> {
        if svg_data.is_empty() {
            return Err(NativeError::invalid_svg("SVG data must not be empty"));
        }

        if svg_data.len() > options.max_input_bytes {
            return Err(NativeError::invalid_svg(format!(
                "SVG input size ({} bytes) exceeds maxInputBytes ({} bytes)",
                svg_data.len(),
                options.max_input_bytes
            )));
        }

        let decompressed;
        let xml_bytes: &[u8] = if svg_data.starts_with(&[0x1f, 0x8b]) {
            decompressed = decompress_svgz_bounded(svg_data, options.max_input_bytes)?;
            &decompressed
        } else {
            svg_data
        };

        let xml_text = std::str::from_utf8(xml_bytes)
            .map_err(|e| NativeError::invalid_svg(format!("SVG data is not valid UTF-8: {e}")))?;

        // Install per-parse recursion depth, nested tree count, and cumulative byte/pixel budgets.
        let _budget_guard = ParseBudgetGuard::enter(options);

        // Always parse via `from_str` so usvg's unbounded `decompress_svgz` is never invoked.
        let tree = usvg::Tree::from_str(xml_text, &options.inner)
            .map_err(|e| NativeError::invalid_svg(format!("Failed to parse SVG: {e}")))?;

        let size = tree.size();
        if !size.width().is_finite()
            || !size.height().is_finite()
            || size.width() <= 0.0
            || size.height() <= 0.0
        {
            return Err(NativeError::invalid_svg(format!(
                "SVG has invalid dimensions: {}x{}",
                size.width(),
                size.height()
            )));
        }

        Ok(Self { tree })
    }

    pub fn width(&self) -> f32 {
        self.tree.size().width()
    }

    pub fn height(&self) -> f32 {
        self.tree.size().height()
    }

    pub fn render_to_png(
        &self,
        fit_type: i32,
        fit_value: f64,
        background_argb: i32,
        max_dimension: i32,
        max_pixels: i64,
    ) -> Result<Vec<u8>, NativeError> {
        let pixmap = self.render_pixmap(
            fit_type,
            fit_value,
            background_argb,
            max_dimension,
            max_pixels,
        )?;
        let png = pixmap
            .encode_png()
            .map_err(|e| NativeError::render_failed(format!("Failed to encode PNG: {e}")))?;
        if png.len() > MAX_JAVA_BYTE_ARRAY_LEN {
            return Err(NativeError::render_failed(format!(
                "Encoded PNG size ({} bytes) exceeds maximum Java byte[] capacity ({MAX_JAVA_BYTE_ARRAY_LEN})",
                png.len()
            )));
        }
        Ok(png)
    }

    /// Renders to straight (un-premultiplied) RGBA byte buffer along with `(width, height)`.
    pub fn render_to_rgba(
        &self,
        fit_type: i32,
        fit_value: f64,
        background_argb: i32,
        max_dimension: i32,
        max_pixels: i64,
    ) -> Result<(Vec<u8>, u32, u32), NativeError> {
        let pixmap = self.render_pixmap(
            fit_type,
            fit_value,
            background_argb,
            max_dimension,
            max_pixels,
        )?;
        let width = pixmap.width();
        let height = pixmap.height();
        let rgba = pixmap.take_demultiplied();
        if rgba.len() > MAX_JAVA_BYTE_ARRAY_LEN {
            return Err(NativeError::render_failed(format!(
                "RGBA output size ({} bytes) exceeds maximum Java byte[] capacity ({MAX_JAVA_BYTE_ARRAY_LEN})",
                rgba.len()
            )));
        }
        Ok((rgba, width, height))
    }

    fn render_pixmap(
        &self,
        fit_type: i32,
        fit_value: f64,
        background_argb: i32,
        max_dimension: i32,
        max_pixels: i64,
    ) -> Result<tiny_skia::Pixmap, NativeError> {
        let max_dim = if max_dimension <= 0 {
            DEFAULT_MAX_DIMENSION
        } else {
            max_dimension as u32
        };

        let effective_max_pixels: u64 = if max_pixels <= 0 {
            DEFAULT_MAX_IMAGE_PIXELS
        } else {
            (max_pixels as u64).min(MAX_ALLOWED_IMAGE_PIXELS)
        };

        let src_size = self.tree.size();
        let src_w = src_size.width() as f64;
        let src_h = src_size.height() as f64;

        let (target_w_f, target_h_f) = match fit_type {
            FIT_ORIGINAL => {
                let int_size = src_size.to_int_size();
                (int_size.width() as f64, int_size.height() as f64)
            }
            FIT_WIDTH => {
                if !fit_value.is_finite() || fit_value < 1.0 {
                    return Err(NativeError::invalid_options(format!(
                        "FitTo.width requires finite value >= 1, got {fit_value}"
                    )));
                }
                let target_w = fit_value.round();
                let scale = target_w / src_w;
                let target_h = (src_h * scale).round().max(1.0);
                (target_w, target_h)
            }
            FIT_HEIGHT => {
                if !fit_value.is_finite() || fit_value < 1.0 {
                    return Err(NativeError::invalid_options(format!(
                        "FitTo.height requires finite value >= 1, got {fit_value}"
                    )));
                }
                let target_h = fit_value.round();
                let scale = target_h / src_h;
                let target_w = (src_w * scale).round().max(1.0);
                (target_w, target_h)
            }
            FIT_SCALE => {
                if !fit_value.is_finite() || fit_value <= 0.0 {
                    return Err(NativeError::invalid_options(format!(
                        "FitTo.scale requires finite factor > 0, got {fit_value}"
                    )));
                }
                let target_w = (src_w * fit_value).round().max(1.0);
                let target_h = (src_h * fit_value).round().max(1.0);
                (target_w, target_h)
            }
            other => {
                return Err(NativeError::invalid_options(format!(
                    "Unknown FitTo type: {other}"
                )));
            }
        };

        if !target_w_f.is_finite()
            || !target_h_f.is_finite()
            || target_w_f < 1.0
            || target_h_f < 1.0
        {
            return Err(NativeError::invalid_options(format!(
                "Computed output dimensions are invalid: {target_w_f}x{target_h_f}"
            )));
        }

        if target_w_f > max_dim as f64 || target_h_f > max_dim as f64 {
            return Err(NativeError::invalid_options(format!(
                "Output dimensions {}x{} exceed maxImageDimension ({max_dim})",
                target_w_f.min(u64::MAX as f64) as u64,
                target_h_f.min(u64::MAX as f64) as u64
            )));
        }

        let target_w = target_w_f as u32;
        let target_h = target_h_f as u32;

        // Checked 64-bit pixel & RGBA byte capacity validation BEFORE allocating Pixmap.
        let total_pixels = (target_w as u64)
            .checked_mul(target_h as u64)
            .ok_or_else(|| {
                NativeError::invalid_options(format!(
                    "Output pixel count overflows u64 for {target_w}x{target_h}"
                ))
            })?;

        if total_pixels > effective_max_pixels {
            return Err(NativeError::invalid_options(format!(
                "Output pixel count {total_pixels} ({target_w}x{target_h}) exceeds maxImagePixels ({effective_max_pixels})"
            )));
        }

        let rgba_bytes = total_pixels.checked_mul(4).ok_or_else(|| {
            NativeError::invalid_options(format!(
                "Output RGBA byte size overflows u64 for {target_w}x{target_h}"
            ))
        })?;
        if rgba_bytes > MAX_JAVA_BYTE_ARRAY_LEN as u64 {
            return Err(NativeError::invalid_options(format!(
                "Output RGBA byte size {rgba_bytes} ({target_w}x{target_h}) exceeds maximum Java byte[] capacity ({MAX_JAVA_BYTE_ARRAY_LEN})"
            )));
        }

        let mut pixmap = tiny_skia::Pixmap::new(target_w, target_h).ok_or_else(|| {
            NativeError::render_failed(format!(
                "Failed to allocate pixmap of size {target_w}x{target_h}"
            ))
        })?;

        let bg = background_argb as u32;
        let bg_a = ((bg >> 24) & 0xFF) as u8;
        if bg_a != 0 {
            let bg_r = ((bg >> 16) & 0xFF) as u8;
            let bg_g = ((bg >> 8) & 0xFF) as u8;
            let bg_b = (bg & 0xFF) as u8;
            pixmap.fill(tiny_skia::Color::from_rgba8(bg_r, bg_g, bg_b, bg_a));
        }

        let sx = (target_w as f64 / src_w) as f32;
        let sy = (target_h as f64 / src_h) as f32;
        let transform = tiny_skia::Transform::from_scale(sx, sy);

        resvg::render(&self.tree, transform, &mut pixmap.as_mut());

        Ok(pixmap)
    }
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use flate2::write::GzEncoder;
    use flate2::Compression;

    use super::*;
    use crate::error::ErrorCode;
    use crate::options::{DEFAULT_MAX_INPUT_BYTES, MAX_NESTED_SVG_DEPTH, MAX_NESTED_SVG_TREES};

    const SAMPLE_SVG: &[u8] = br#"<svg xmlns="http://www.w3.org/2000/svg" width="100" height="50">
        <rect x="0" y="0" width="100" height="50" fill="rgba(255, 0, 0, 0.5)"/>
    </svg>"#;

    fn default_opts() -> NativeOptions {
        NativeOptions::new(
            96.0,
            None,
            false,
            DEFAULT_MAX_INPUT_BYTES,
            DEFAULT_MAX_DIMENSION as i32,
            DEFAULT_MAX_IMAGE_PIXELS as i64,
        )
        .unwrap()
    }

    fn base64_encode(input: &[u8]) -> String {
        const TABLE: &[u8; 64] =
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
        for chunk in input.chunks(3) {
            let b0 = chunk[0] as u32;
            let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
            let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
            let n = (b0 << 16) | (b1 << 8) | b2;
            out.push(TABLE[((n >> 18) & 63) as usize] as char);
            out.push(TABLE[((n >> 12) & 63) as usize] as char);
            out.push(if chunk.len() > 1 {
                TABLE[((n >> 6) & 63) as usize] as char
            } else {
                '='
            });
            out.push(if chunk.len() > 2 {
                TABLE[(n & 63) as usize] as char
            } else {
                '='
            });
        }
        out
    }

    fn gzip_bytes(data: &[u8]) -> Vec<u8> {
        let mut enc = GzEncoder::new(Vec::new(), Compression::best());
        enc.write_all(data).unwrap();
        enc.finish().unwrap()
    }

    fn count_nested_svg_images(group: &usvg::Group) -> usize {
        let mut total = 0;
        for child in group.children() {
            match child {
                usvg::Node::Group(g) => total += count_nested_svg_images(g),
                usvg::Node::Image(img) => {
                    if let usvg::ImageKind::SVG(sub) = img.kind() {
                        total += 1 + count_nested_svg_images(sub.root());
                    }
                }
                _ => {}
            }
        }
        total
    }

    #[test]
    fn renders_png_and_demultiplied_rgba() {
        let opts = default_opts();
        let doc = NativeDocument::parse(&opts, SAMPLE_SVG).unwrap();
        assert_eq!(doc.width(), 100.0);
        assert_eq!(doc.height(), 50.0);

        let png = doc
            .render_to_png(
                FIT_ORIGINAL,
                0.0,
                0,
                16_384,
                DEFAULT_MAX_IMAGE_PIXELS as i64,
            )
            .unwrap();
        assert!(png.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]));

        let (rgba, w, h) = doc
            .render_to_rgba(
                FIT_WIDTH,
                200.0,
                0,
                16_384,
                DEFAULT_MAX_IMAGE_PIXELS as i64,
            )
            .unwrap();
        assert_eq!((w, h), (200, 100));
        assert_eq!(rgba.len(), (200 * 100 * 4) as usize);
        let idx = ((50 * 200 + 100) * 4) as usize;
        assert!(
            rgba[idx] >= 250,
            "expected demultiplied R≈255, got {}",
            rgba[idx]
        );
        assert_eq!(rgba[idx + 1], 0);
        assert_eq!(rgba[idx + 2], 0);
        assert!((rgba[idx + 3] as i32 - 128).abs() <= 2);
    }

    #[test]
    fn enforces_max_dimension_and_pixel_guards_before_allocation() {
        let opts = default_opts();
        let doc = NativeDocument::parse(&opts, SAMPLE_SVG).unwrap();

        let err = doc
            .render_to_png(FIT_WIDTH, 500.0, 0, 256, DEFAULT_MAX_IMAGE_PIXELS as i64)
            .unwrap_err();
        assert_eq!(err.code, ErrorCode::InvalidOptions);

        let err_overflow = doc
            .render_to_rgba(FIT_WIDTH, 32_768.0, 0, 65_536, i64::MAX)
            .unwrap_err();
        assert_eq!(err_overflow.code, ErrorCode::InvalidOptions);

        let err_pixels = doc
            .render_to_rgba(FIT_WIDTH, 100.0, 0, 16_384, 1_000)
            .unwrap_err();
        assert_eq!(err_pixels.code, ErrorCode::InvalidOptions);
    }

    #[test]
    fn rejects_invalid_svg() {
        let opts = default_opts();
        let err = NativeDocument::parse(&opts, b"<not-svg").unwrap_err();
        assert_eq!(err.code, ErrorCode::InvalidSvg);
    }

    #[test]
    fn enforces_bounded_svgz_and_supports_multi_member_svgz() {
        let mut big_svg = String::from(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><!-- "#,
        );
        big_svg.push_str(&"A".repeat(20_000));
        big_svg.push_str(" --><rect width=\"8\" height=\"8\" fill=\"#ff0000\"/></svg>");

        let svgz = gzip_bytes(big_svg.as_bytes());
        assert!(svgz.len() < 512, "compressed payload should be tiny");

        let tight_opts = NativeOptions::new(96.0, None, false, 4_096, 64, 4096).unwrap();
        let err = NativeDocument::parse(&tight_opts, &svgz).unwrap_err();
        assert_eq!(err.code, ErrorCode::InvalidSvg);

        let ok_opts = NativeOptions::new(96.0, None, false, 64 * 1024, 64, 4096).unwrap();
        let doc = NativeDocument::parse(&ok_opts, &svgz).unwrap();
        assert_eq!((doc.width(), doc.height()), (8.0, 8.0));

        // RFC 1952 multi-member SVGZ (two concatenated gzip streams)
        let part1 = gzip_bytes(br#"<svg xmlns="http://www.w3.org/2000/svg" width="12" height="6">"#);
        let part2 = gzip_bytes(br##"<rect width="12" height="6" fill="#00ff00"/></svg>"##);
        let mut multi_member = Vec::with_capacity(part1.len() + part2.len());
        multi_member.extend_from_slice(&part1);
        multi_member.extend_from_slice(&part2);

        let multi_doc = NativeDocument::parse(&ok_opts, &multi_member).unwrap();
        assert_eq!((multi_doc.width(), multi_doc.height()), (12.0, 6.0));
    }

    #[test]
    fn bounds_nested_svg_recursion_depth_and_branching_trees() {
        // 1. Deep linear nesting (1000 layers) must NOT overflow a 1 MiB stack; stops at MAX_NESTED_SVG_DEPTH.
        let mut deep = String::from(
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><rect width="8" height="8" fill="#ff0000"/></svg>"##,
        );
        for _ in 0..80 {
            let b64 = base64_encode(&gzip_bytes(deep.as_bytes()));
            deep = format!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><image href="data:image/svg+xml;base64,{b64}" width="8" height="8"/></svg>"#
            );
        }
        let deep_svgz = gzip_bytes(deep.as_bytes());

        let handle = std::thread::Builder::new()
            .stack_size(1024 * 1024)
            .spawn(move || {
                let opts = default_opts();
                let doc = NativeDocument::parse(&opts, &deep_svgz).unwrap();
                let nested = count_nested_svg_images(doc.tree.root());
                assert!(
                    nested <= MAX_NESTED_SVG_DEPTH,
                    "Expected at most {MAX_NESTED_SVG_DEPTH} nested linear trees, got {nested}"
                );
            })
            .unwrap();
        handle.join().unwrap();

        // 2. Branching billion-laughs (8^4 = 4096 potential trees) must be capped at MAX_NESTED_SVG_TREES.
        let mut layer = String::from(
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><rect width="8" height="8" fill="#00ff00"/></svg>"##,
        );
        for _ in 0..4 {
            let b64 = base64_encode(&gzip_bytes(layer.as_bytes()));
            let mut next =
                String::from(r#"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">"#);
            for _ in 0..8 {
                next.push_str(&format!(
                    r#"<image href="data:image/svg+xml;base64,{b64}" width="8" height="8"/>"#
                ));
            }
            next.push_str("</svg>");
            layer = next;
        }
        let bomb_svgz = gzip_bytes(layer.as_bytes());
        let opts = default_opts();
        let doc = NativeDocument::parse(&opts, &bomb_svgz).unwrap();
        let nested_count = count_nested_svg_images(doc.tree.root());
        assert!(
            nested_count <= MAX_NESTED_SVG_TREES,
            "Expected nested SVG tree count <= {MAX_NESTED_SVG_TREES}, got {nested_count}"
        );
    }

    #[test]
    fn blocks_jpeg_0xff_fill_header_differential_and_enforces_builder_pixel_budget() {
        // Construct a JPEG header with ITU-T.81 0xFF fill byte + COM segment containing a fake 1x1 SOF0,
        // followed by a real SOF0 declaring 10000x8000 (80M pixels > 64M default budget).
        let mut fake_jpeg = Vec::new();
        fake_jpeg.extend_from_slice(&[0xFF, 0xD8]); // SOI
        fake_jpeg.extend_from_slice(&[0xFF, 0xFF, 0xFE, 0xFF, 0xF0]); // 0xFF fill + COM len=65520
        let com_payload_len = 0xFFF0usize - 2;
        let mut com_body = vec![0u8; com_payload_len];
        // Place a fake 1x1 SOF0 at offset 65278 inside COM body where naive scanners seek
        let fake_sof0: [u8; 13] = [
            0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00,
        ];
        com_body[65_278..65_278 + fake_sof0.len()].copy_from_slice(&fake_sof0);
        fake_jpeg.extend_from_slice(&com_body);
        // Real SOF0: height=8000 (0x1F40), width=10000 (0x2710)
        fake_jpeg.extend_from_slice(&[
            0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x1F, 0x40, 0x27, 0x10, 0x01, 0x01, 0x11, 0x00,
        ]);
        fake_jpeg.extend_from_slice(&[0xFF, 0xD9]); // EOI

        let jpeg_svg = format!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><image href="data:image/jpeg;base64,{}" width="8" height="8"/></svg>"#,
            base64_encode(&fake_jpeg)
        );

        let opts = default_opts();
        let doc = NativeDocument::parse(&opts, jpeg_svg.as_bytes()).unwrap();
        assert!(
            doc.tree.root().children().is_empty(),
            "Oversized JPEG with 0xFF fill / COM spoofed SOF0 must be rejected by zune-jpeg header validator"
        );

        // Enforce caller's tight maxImageDimension / maxImagePixels on embedded PNG
        let mut big_pix = tiny_skia::Pixmap::new(128, 128).unwrap();
        big_pix.fill(tiny_skia::Color::from_rgba8(0x11, 0x22, 0x33, 0xFF));
        let png_b64 = base64_encode(&big_pix.encode_png().unwrap());
        let png_svg = format!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"><image href="data:image/png;base64,{png_b64}" width="8" height="8"/></svg>"#
        );

        let tight_opts = NativeOptions::new(96.0, None, false, 1024 * 1024, 64, 4_096).unwrap();
        let doc_tight = NativeDocument::parse(&tight_opts, png_svg.as_bytes()).unwrap();
        let (rgba, _, _) = doc_tight
            .render_to_rgba(FIT_ORIGINAL, 0.0, 0, 64, 4_096)
            .unwrap();
        assert!(
            rgba.iter().all(|&b| b == 0),
            "Embedded 128x128 PNG must be rejected when maxImageDimension=64 / maxImagePixels=4096"
        );

        // Cumulative pixel budget across multiple embedded images: 3 x (32x32 = 1024px) under budget 2048px
        let mut small_pix = tiny_skia::Pixmap::new(32, 32).unwrap();
        small_pix.fill(tiny_skia::Color::from_rgba8(0xAA, 0xBB, 0xCC, 0xFF));
        let small_b64 = base64_encode(&small_pix.encode_png().unwrap());
        let multi_img_svg = format!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32">
                <image href="data:image/png;base64,{small_b64}" width="32" height="32"/>
                <image href="data:image/png;base64,{small_b64}" width="32" height="32"/>
                <image href="data:image/png;base64,{small_b64}" width="32" height="32"/>
            </svg>"#
        );
        let budget_opts = NativeOptions::new(96.0, None, false, 1024 * 1024, 64, 2_048).unwrap();
        let doc_budget = NativeDocument::parse(&budget_opts, multi_img_svg.as_bytes()).unwrap();
        assert_eq!(
            doc_budget.tree.root().children().len(),
            2,
            "Only 2 of 3 embedded 32x32 images should fit inside cumulative 2048-pixel budget"
        );
    }

    #[test]
    fn blocks_local_filesystem_image_href_by_default() {
        let mut pix = tiny_skia::Pixmap::new(8, 8).unwrap();
        pix.fill(tiny_skia::Color::from_rgba8(0x33, 0x44, 0x55, 0xFF));
        let png_bytes = pix.encode_png().unwrap();

        let tmp_png =
            std::env::temp_dir().join(format!("resvg4j-secret-test-{}.png", std::process::id()));
        std::fs::write(&tmp_png, &png_bytes).unwrap();

        let svg = format!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                <image href="{}" x="0" y="0" width="8" height="8"/>
            </svg>"#,
            tmp_png.display()
        );

        let opts = default_opts();
        let doc = NativeDocument::parse(&opts, svg.as_bytes()).unwrap();
        let (rgba, w, h) = doc
            .render_to_rgba(
                FIT_ORIGINAL,
                0.0,
                0,
                16_384,
                DEFAULT_MAX_IMAGE_PIXELS as i64,
            )
            .unwrap();
        let _ = std::fs::remove_file(&tmp_png);

        assert_eq!((w, h), (8, 8));
        assert!(
            rgba.iter().all(|&b| b == 0),
            "Host image pixels leaked into rendered output!"
        );
    }

    #[test]
    fn load_fonts_dir_handles_corrupt_empty_and_multi_symlink_loops() {
        let base =
            std::env::temp_dir().join(format!("resvg4j-fontdir-test-{}", std::process::id()));
        let empty_dir = base.join("empty");
        let bad_dir = base.join("corrupt");
        let loop_dir = base.join("symlink-loop");
        let _ = std::fs::remove_dir_all(&base);
        std::fs::create_dir_all(&empty_dir).unwrap();
        std::fs::create_dir_all(&bad_dir).unwrap();
        std::fs::create_dir_all(&loop_dir).unwrap();
        std::fs::write(bad_dir.join("broken.ttf"), b"not a valid font").unwrap();

        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(".", loop_dir.join("s1")).unwrap();
            std::os::unix::fs::symlink(".", loop_dir.join("s2")).unwrap();
        }

        let mut opts = default_opts();
        assert!(opts.load_fonts_dir(empty_dir.to_str().unwrap()).is_ok());
        // Multi-symlink cycle must return immediately without hanging
        assert!(opts.load_fonts_dir(loop_dir.to_str().unwrap()).is_ok());

        let err = opts.load_fonts_dir(bad_dir.to_str().unwrap()).unwrap_err();
        assert_eq!(err.code, ErrorCode::FontLoadFailed);

        let _ = std::fs::remove_dir_all(&base);
    }
}
