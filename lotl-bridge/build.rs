fn main() {
    uniffi::generate_scaffolding("src/lotl.udl").expect("Failed to generate UniFFI scaffolding");
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=src/lotl.udl");
}
