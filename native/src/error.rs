use std::fmt;

/// Stable native error codes mapped explicitly in `dev.rsgo.resvg4j.ResvgException.fromNativeCode`.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ErrorCode {
    InvalidSvg = 0,
    InvalidOptions = 1,
    FontLoadFailed = 2,
    RenderFailed = 3,
    NativeLoadFailed = 4,
    InternalError = 5,
}

#[derive(Debug, Clone)]
pub struct NativeError {
    pub code: ErrorCode,
    pub message: String,
}

impl NativeError {
    pub fn new(code: ErrorCode, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }

    pub fn invalid_svg(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::InvalidSvg, message)
    }

    pub fn invalid_options(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::InvalidOptions, message)
    }

    pub fn font_load_failed(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::FontLoadFailed, message)
    }

    pub fn render_failed(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::RenderFailed, message)
    }

    pub fn internal_error(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::InternalError, message)
    }
}

impl fmt::Display for NativeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:?}: {}", self.code, self.message)
    }
}

impl std::error::Error for NativeError {}
