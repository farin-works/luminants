fn main() {
    println!("cargo:rerun-if-env-changed=LUMINANTS_MANIFEST_PUBLIC_KEY");
    println!("cargo:rerun-if-env-changed=LUMINANTS_MANIFEST_PUBLIC_KEYS");
    println!("cargo:rerun-if-env-changed=LUMINANTS_ASSET_HOSTS");
    println!("cargo:rerun-if-env-changed=LUMINANTS_MICROSOFT_CLIENT_ID");
    println!("cargo:rerun-if-env-changed=LUMINANTS_MICROSOFT_REDIRECT_URI");
    tauri_build::build();
}
