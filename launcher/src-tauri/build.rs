fn main() {
    println!("cargo:rerun-if-changed=../src/assets/manifest.json");
    tauri_build::build();
}
