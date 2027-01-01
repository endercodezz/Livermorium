//! Links NVIDIA's DLSS SDK when LIVERMORIUM_DLSS_SDK names a local copy of it. The SDK never enters the repository.
use std::{env, path::Path};

const SDK: &str = "LIVERMORIUM_DLSS_SDK";

fn main() {
    println!("cargo::rustc-check-cfg=cfg(dlss)");
    println!("cargo::rerun-if-env-changed={SDK}");
    println!("cargo::rerun-if-changed=build.rs");
    let Ok(sdk) = env::var(SDK) else { return };
    if sdk.is_empty() {
        return;
    }
    let target = env::var("TARGET").unwrap_or_default();
    assert!(
        target == "x86_64-pc-windows-msvc",
        "{SDK} is only supported for x86_64-pc-windows-msvc, not {target}"
    );
    let folder = Path::new(&sdk).join("lib/Windows_x86_64/x64");
    let library = folder.join("nvsdk_ngx_d.lib");
    assert!(library.is_file(), "{SDK}: {} is missing", library.display());
    println!("cargo::rerun-if-changed={}", library.display());
    println!("cargo::rustc-link-search=native={}", folder.display());
    println!("cargo::rustc-link-lib=nvsdk_ngx_d");
    for system in ["advapi32", "shell32", "user32", "version"] {
        println!("cargo::rustc-link-lib={system}");
    }
    println!("cargo::rustc-cfg=dlss");
}
