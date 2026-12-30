use std::env;
use std::path::PathBuf;
use std::process::Command;

fn main() {
    if let Ok(xkb_lib) = env::var("XKB_LIB_DIR") {
        println!("cargo:rustc-link-search=native={xkb_lib}");
        println!("cargo:rustc-link-lib=static=xkbcommon");
    }

    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
    let glslang = env::var("GLSLANG_VALIDATOR").unwrap_or_else(|_| "glslangValidator".to_string());

    for (src, dst) in [
        ("shaders/shader.vert", "shader.vert.spv"),
        ("shaders/shader.frag", "shader.frag.spv"),
    ] {
        println!("cargo:rerun-if-changed={src}");
        let status = Command::new(&glslang)
            .args(["-V100", "-o", out_dir.join(dst).to_str().unwrap(), src])
            .status()
            .expect("Failed to execute glslangValidator");
        assert!(status.success(), "glslangValidator failed for {src}");
    }
}
