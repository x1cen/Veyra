pub mod client;
pub mod dns_codec;
pub mod ffi;

pub use client::{
    spawn_slipstream_session, SlipstreamReader, SlipstreamSession, SlipstreamStream,
    SlipstreamWriter,
};
pub use dns_codec::{
    compute_slipstream_mtu, decode_slipstream_query, decode_slipstream_response,
    encode_slipstream_query, encode_slipstream_response, SLIPSTREAM_ALPN, SLIPSTREAM_SERVER_MTU,
    SLIPSTREAM_SNI,
};
