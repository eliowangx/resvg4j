//! Native Rust backend for resvg4j.
//!
//! Exposes both:
//! - `jni_bridge`: thin JNI layer for Java 17+ baseline compatibility (private module; symbols
//!   exported only in `cdylib`).
//! - `c_api`: stable C-ABI symbols for Java 22+ FFM (Project Panama) downcalls via Multi-Release JAR.

pub mod c_api;
pub mod error;
mod jni_bridge;
pub mod options;
pub mod render;
