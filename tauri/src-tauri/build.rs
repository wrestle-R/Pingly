use std::path::PathBuf;
use std::process::Command;

fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").expect("Cargo target OS");
    let target_arch = std::env::var("CARGO_CFG_TARGET_ARCH").expect("Cargo target architecture");
    let go_os = if target_os == "macos" {
        "darwin"
    } else {
        &target_os
    };
    let go_arch = match target_arch.as_str() {
        "x86_64" => "amd64",
        "aarch64" => "arm64",
        _ => panic!("unsupported Pingly desktop target architecture"),
    };
    let output = PathBuf::from(std::env::var_os("OUT_DIR").expect("Cargo output directory")).join(
        if target_os == "windows" {
            "pingly-tailnet.exe"
        } else {
            "pingly-tailnet"
        },
    );
    println!("cargo:rerun-if-changed=../native/tailnet");
    let result = Command::new("go")
        .current_dir("../native/tailnet")
        .env("GOOS", go_os)
        .env("GOARCH", go_arch)
        .env("CGO_ENABLED", "0")
        .args([
            "build",
            "-mod=readonly",
            "-tags=ts_omit_logtail",
            "-trimpath",
            "-ldflags=-s -w",
            "-o",
        ])
        .arg(&output)
        .arg("./cmd/pingly-tailnet")
        .status()
        .expect("install the pinned Go toolchain to build Pingly's Tailscale helper");
    assert!(
        result.success(),
        "could not build Pingly's Tailscale helper"
    );
    println!(
        "cargo:rustc-env=PINGLY_BUILT_TAILNET_HELPER={}",
        output.display()
    );
    tauri_build::build();
}
