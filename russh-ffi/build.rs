// cargo-zigbuild cross Windows (gnu) 時 JNI #[no_mangle] symbol 預設不 export，
// dll 載入成功但 UnsatisfiedLinkError（--export-all-symbols 對 zig cc 無效）。
// 明確產生 .def export 清單交給 linker。
fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_env = std::env::var("CARGO_CFG_TARGET_ENV").unwrap_or_default();
    if target_os == "windows" && target_env == "gnu" {
        let out_dir = std::env::var("OUT_DIR").unwrap();
        let def_path = std::path::Path::new(&out_dir).join("exports.def");
        std::fs::write(
            &def_path,
            "EXPORTS\n    Java_idv_neo_communication_russh_RusshNative_connect\n    Java_idv_neo_communication_russh_RusshNative_write\n    Java_idv_neo_communication_russh_RusshNative_resize\n    Java_idv_neo_communication_russh_RusshNative_close\n",
        )
        .unwrap();
        println!("cargo:rustc-link-arg={}", def_path.display());
    }
}
