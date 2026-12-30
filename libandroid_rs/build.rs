use std::env;
use std::path::PathBuf;

fn main() {
    println!("cargo:rustc-link-lib=android");
    println!("cargo:rerun-if-changed=libandroid_wrapper.h");

    let sysroot = env::var("ANDROID_NDK_SYSROOT").expect("ANDROID_NDK_SYSROOT not set");
    let mut builder = bindgen::Builder::default()
        .header("libandroid_wrapper.h")
        .clang_arg(format!("--sysroot={sysroot}"))
        .clang_arg("--target=aarch64-linux-android33");

    if let Ok(clang_inc) = env::var("ANDROID_NDK_CLANG_INC") {
        if !clang_inc.is_empty() {
            builder = builder.clang_arg("-isystem").clang_arg(clang_inc);
        }
    }

    let bindings = builder
        .default_enum_style(bindgen::EnumVariation::Consts)
        .blocklist_type("JNIEnv")
        .blocklist_type("jobject")
        .raw_line("use jni_sys::{JNIEnv, jobject};")
        .generate()
        .expect("Unable to generate android_rs bindings");

    let out_path = PathBuf::from(env::var("OUT_DIR").unwrap());
    bindings
        .write_to_file(out_path.join("bindings.rs"))
        .expect("Couldn't write bindings.rs");
}
