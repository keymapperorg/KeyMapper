use std::path::Path;

fn main() {
    // The schema is shared with the Gradle build, which generates the Java classes.
    let proto_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../proto");
    let proto = proto_dir.join("key_map_engine.proto");

    // Use a vendored protoc so that nothing needs to be installed on the build machine.
    let protoc = protoc_bin_vendored::protoc_bin_path().expect("vendored protoc not found");

    prost_build::Config::new()
        .protoc_executable(protoc)
        .compile_protos(&[&proto], &[&proto_dir])
        .expect("Failed to compile proto files");

    println!("cargo:rerun-if-changed={}", proto.display());
}
