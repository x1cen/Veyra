use std::env;
use std::path::PathBuf;

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let picoquic_dir = manifest_dir.join("vendor/picoquic");
    let picotls_dir = manifest_dir.join("vendor/picotls");
    let csrc_dir = manifest_dir.join("csrc");

    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=veyra_dnstunnel.map");
    println!("cargo:rerun-if-changed=csrc/slipstream_shim.c");

    let openssl_include = env::var("DEP_OPENSSL_INCLUDE")
        .expect("DEP_OPENSSL_INCLUDE must be provided by openssl-sys");

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_default();

    // 1. Compile picoquic-core + our clean FFI shim BEFORE picotls so static linking
    // resolves symbols left-to-right: veyra_picoquic -> veyra_picotls -> openssl-sys.
    let mut pq = cc::Build::new();
    pq.warnings(false)
        .pic(true)
        .flag_if_supported("-std=gnu11")
        .flag_if_supported("-fvisibility=hidden")
        .flag_if_supported("-ffunction-sections")
        .flag_if_supported("-fdata-sections")
        .flag_if_supported("-fno-signed-zeros")
        .flag_if_supported("-fno-trapping-math")
        .define("_GNU_SOURCE", None)
        .define("DISABLE_DEBUG_PRINTF", None)
        .define("PTLS_WITHOUT_FUSION", None)
        .include(picoquic_dir.join("picoquic"))
        .include(picotls_dir.join("include"))
        .include(&openssl_include);

    let picoquic_files = [
        "picoquic/bbr.c",
        "picoquic/bbr1.c",
        "picoquic/bytestream.c",
        "picoquic/cc_common.c",
        "picoquic/config.c",
        "picoquic/cubic.c",
        "picoquic/fastcc.c",
        "picoquic/frames.c",
        "picoquic/intformat.c",
        "picoquic/logger.c",
        "picoquic/logwriter.c",
        "picoquic/loss_recovery.c",
        "picoquic/newreno.c",
        "picoquic/pacing.c",
        "picoquic/packet.c",
        "picoquic/performance_log.c",
        "picoquic/picohash.c",
        "picoquic/picoquic_lb.c",
        "picoquic/picoquic_ptls_fusion.c",
        "picoquic/picoquic_ptls_minicrypto.c",
        "picoquic/picoquic_ptls_openssl.c",
        "picoquic/picoquic_mbedtls.c",
        "picoquic/picosocks.c",
        "picoquic/picosplay.c",
        "picoquic/port_blocking.c",
        "picoquic/prague.c",
        "picoquic/quicctx.c",
        "picoquic/sacks.c",
        "picoquic/sender.c",
        "picoquic/sim_link.c",
        "picoquic/spinbit.c",
        "picoquic/ticket_store.c",
        "picoquic/timing.c",
        "picoquic/token_store.c",
        "picoquic/tls_api.c",
        "picoquic/transport.c",
        "picoquic/unified_log.c",
        "picoquic/util.c",
    ];

    for rel in &picoquic_files {
        pq.file(picoquic_dir.join(rel));
    }
    pq.file(csrc_dir.join("slipstream_shim.c"));
    pq.compile("veyra_picoquic");

    // 2. Compile picotls (core + minicrypto + openssl) with hidden visibility.
    let mut ptls = cc::Build::new();
    ptls.warnings(false)
        .pic(true)
        .flag_if_supported("-std=gnu99")
        .flag_if_supported("-fvisibility=hidden")
        .flag_if_supported("-ffunction-sections")
        .flag_if_supported("-fdata-sections")
        .define("_GNU_SOURCE", None)
        .define("PTLS_WITHOUT_FUSION", None)
        .include(picotls_dir.join("include"))
        .include(picotls_dir.join("deps/cifra/src"))
        .include(picotls_dir.join("deps/cifra/src/ext"))
        .include(picotls_dir.join("deps/micro-ecc"))
        .include(&openssl_include);

    // NDK 27 Clang rejects micro-ecc's legacy `.syntax divided` ARM32 inline asm (asm_arm.inc).
    // uECC_PLATFORM=0 (uECC_arch_other) selects the portable 32-bit C implementation.
    if target_arch == "arm" {
        ptls.define("uECC_PLATFORM", "0");
    }

    let picotls_files = [
        // picotls-core
        "lib/hpke.c",
        "lib/picotls.c",
        "lib/pembase64.c",
        // picotls-minicrypto
        "deps/micro-ecc/uECC.c",
        "deps/cifra/src/aes.c",
        "deps/cifra/src/blockwise.c",
        "deps/cifra/src/chacha20.c",
        "deps/cifra/src/chash.c",
        "deps/cifra/src/curve25519.c",
        "deps/cifra/src/drbg.c",
        "deps/cifra/src/hmac.c",
        "deps/cifra/src/gcm.c",
        "deps/cifra/src/gf128.c",
        "deps/cifra/src/modes.c",
        "deps/cifra/src/poly1305.c",
        "deps/cifra/src/sha256.c",
        "deps/cifra/src/sha512.c",
        "lib/cifra.c",
        "lib/cifra/x25519.c",
        "lib/cifra/chacha20.c",
        "lib/cifra/aes128.c",
        "lib/cifra/aes256.c",
        "lib/cifra/random.c",
        "lib/minicrypto-pem.c",
        "lib/uecc.c",
        "lib/asn1.c",
        "lib/ffx.c",
        // picotls-openssl
        "lib/openssl.c",
    ];

    for rel in &picotls_files {
        ptls.file(picotls_dir.join(rel));
    }
    ptls.compile("veyra_picotls");

    // 3. Enforce strict symbol visibility on the Android/Linux cdylib so vendored
    // OpenSSL, picotls, and picoquic symbols never collide with Telegram's BoringSSL.
    if target_os == "android" || target_os == "linux" {
        let map_path = manifest_dir.join("veyra_dnstunnel.map");
        println!(
            "cargo:rustc-cdylib-link-arg=-Wl,--version-script={}",
            map_path.display()
        );
        println!("cargo:rustc-cdylib-link-arg=-Wl,--gc-sections");
        println!("cargo:rustc-cdylib-link-arg=-Wl,-Bsymbolic");
    }
}
