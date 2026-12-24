// cargo-zigbuild cross Windows (gnu) 時 JNI #[no_mangle] symbol 預設不 export，
// dll 載入成功但 UnsatisfiedLinkError。強制 export all symbols。
// 用 build.rs 而非 .cargo/config：cargo 以 cwd 找 config，Gradle 呼叫時 cwd 不保證。
fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_env = std::env::var("CARGO_CFG_TARGET_ENV").unwrap_or_default();
    if target_os == "windows" && target_env == "gnu" {
        println!("cargo:rustc-link-arg=-Wl,--export-all-symbols");
    }
}
