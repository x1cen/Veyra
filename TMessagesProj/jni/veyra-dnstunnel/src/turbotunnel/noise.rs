use snow::params::NoiseParams;
use snow::{Builder, StatelessTransportState};
use std::sync::Arc;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const DNSTT_NOISE_PATTERN: &str = "Noise_NK_25519_ChaChaPoly_BLAKE2s";
pub const DNSTT_NOISE_PROLOGUE: &[u8] = b"dnstt 2020-04-13";
pub const MAX_NOISE_CHUNK: usize = 4096;
const TAG_LEN: usize = 16;

pub struct NoiseKeypair {
    pub private: [u8; 32],
    pub public: [u8; 32],
}

pub fn generate_keypair() -> Result<NoiseKeypair, String> {
    let params: NoiseParams = DNSTT_NOISE_PATTERN
        .parse()
        .map_err(|e| format!("Invalid noise pattern: {e}"))?;
    let kp = Builder::new(params)
        .generate_keypair()
        .map_err(|e| format!("Keygen failed: {e}"))?;
    let mut private = [0u8; 32];
    let mut public = [0u8; 32];
    private.copy_from_slice(&kp.private);
    public.copy_from_slice(&kp.public);
    Ok(NoiseKeypair { private, public })
}

async fn read_framed<R: AsyncRead + Unpin>(r: &mut R) -> Result<Vec<u8>, String> {
    let mut len_buf = [0u8; 2];
    r.read_exact(&mut len_buf)
        .await
        .map_err(|e| format!("Noise read length error: {e}"))?;
    let len = u16::from_be_bytes(len_buf) as usize;
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf)
        .await
        .map_err(|e| format!("Noise read payload error: {e}"))?;
    Ok(buf)
}

async fn write_framed<W: AsyncWrite + Unpin>(w: &mut W, msg: &[u8]) -> Result<(), String> {
    if msg.len() > u16::MAX as usize {
        return Err(format!("Noise frame too large: {}", msg.len()));
    }
    let len_buf = (msg.len() as u16).to_be_bytes();
    w.write_all(&len_buf)
        .await
        .map_err(|e| format!("Noise write length error: {e}"))?;
    w.write_all(msg)
        .await
        .map_err(|e| format!("Noise write payload error: {e}"))?;
    w.flush()
        .await
        .map_err(|e| format!("Noise flush error: {e}"))?;
    Ok(())
}

pub struct NoiseReader<R> {
    inner: R,
    state: Arc<StatelessTransportState>,
    nonce: u64,
    pending: Vec<u8>,
    pending_pos: usize,
}

pub struct NoiseWriter<W> {
    inner: W,
    state: Arc<StatelessTransportState>,
    nonce: u64,
}

impl<R: AsyncRead + Unpin> NoiseReader<R> {
    pub async fn read_chunk(&mut self) -> Result<Option<Vec<u8>>, String> {
        let mut len_buf = [0u8; 2];
        match self.inner.read_exact(&mut len_buf).await {
            Ok(_) => {}
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
            Err(e) => return Err(format!("Noise transport read len error: {e}")),
        }
        let len = u16::from_be_bytes(len_buf) as usize;
        if len < TAG_LEN {
            return Err("Noise ciphertext shorter than Poly1305 tag".to_string());
        }
        let mut cipher = vec![0u8; len];
        self.inner
            .read_exact(&mut cipher)
            .await
            .map_err(|e| format!("Noise transport read body error: {e}"))?;
        let mut plain = vec![0u8; len];
        let n = self
            .state
            .read_message(self.nonce, &cipher, &mut plain)
            .map_err(|e| format!("Noise decrypt error: {e}"))?;
        self.nonce = self
            .nonce
            .checked_add(1)
            .ok_or_else(|| "Noise recv nonce overflow".to_string())?;
        plain.truncate(n);
        Ok(Some(plain))
    }

    pub async fn read_exact_bytes(&mut self, dst: &mut [u8]) -> Result<(), String> {
        let mut filled = 0usize;
        while filled < dst.len() {
            if self.pending_pos < self.pending.len() {
                let avail = self.pending.len() - self.pending_pos;
                let take = avail.min(dst.len() - filled);
                dst[filled..filled + take]
                    .copy_from_slice(&self.pending[self.pending_pos..self.pending_pos + take]);
                self.pending_pos += take;
                filled += take;
                if self.pending_pos == self.pending.len() {
                    self.pending.clear();
                    self.pending_pos = 0;
                }
                continue;
            }
            match self.read_chunk().await? {
                Some(chunk) => {
                    self.pending = chunk;
                    self.pending_pos = 0;
                }
                None => return Err("EOF on Noise stream".to_string()),
            }
        }
        Ok(())
    }
}

impl<W: AsyncWrite + Unpin> NoiseWriter<W> {
    pub async fn write_all_encrypted(&mut self, mut data: &[u8]) -> Result<(), String> {
        let mut out = vec![0u8; MAX_NOISE_CHUNK + TAG_LEN];
        while !data.is_empty() {
            let take = data.len().min(MAX_NOISE_CHUNK);
            let n = self
                .state
                .write_message(self.nonce, &data[..take], &mut out)
                .map_err(|e| format!("Noise encrypt error: {e}"))?;
            self.nonce = self
                .nonce
                .checked_add(1)
                .ok_or_else(|| "Noise send nonce overflow".to_string())?;
            write_framed(&mut self.inner, &out[..n]).await?;
            data = &data[take..];
        }
        Ok(())
    }
}

/// Completes the DNSTT `Noise_NK_25519_ChaChaPoly_BLAKE2s` client handshake over `(reader, writer)`.
pub async fn client_handshake<R, W>(
    mut reader: R,
    mut writer: W,
    server_pubkey: &[u8; 32],
) -> Result<(NoiseReader<R>, NoiseWriter<W>), String>
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let params: NoiseParams = DNSTT_NOISE_PATTERN
        .parse()
        .map_err(|e| format!("Invalid noise params: {e}"))?;
    let mut hs = Builder::new(params)
        .prologue(DNSTT_NOISE_PROLOGUE)
        .remote_public_key(server_pubkey)
        .build_initiator()
        .map_err(|e| format!("Noise initiator init failed: {e}"))?;

    // -> e, es
    let mut msg = vec![0u8; 128];
    let n = hs
        .write_message(&[], &mut msg)
        .map_err(|e| format!("Noise client msg1 error: {e}"))?;
    write_framed(&mut writer, &msg[..n]).await?;

    // <- e, ee
    let resp = read_framed(&mut reader).await?;
    let mut payload = vec![0u8; resp.len()];
    let p_len = hs
        .read_message(&resp, &mut payload)
        .map_err(|e| format!("Noise server msg2 error: {e}"))?;
    if p_len != 0 {
        return Err("Unexpected non-empty server handshake payload".to_string());
    }

    let state = Arc::new(
        hs.into_stateless_transport_mode()
            .map_err(|e| format!("Noise transport mode error: {e}"))?,
    );
    Ok((
        NoiseReader {
            inner: reader,
            state: state.clone(),
            nonce: 0,
            pending: Vec::new(),
            pending_pos: 0,
        },
        NoiseWriter {
            inner: writer,
            state,
            nonce: 0,
        },
    ))
}

/// Completes the DNSTT `Noise_NK_25519_ChaChaPoly_BLAKE2s` server handshake (used in tests).
pub async fn server_handshake<R, W>(
    mut reader: R,
    mut writer: W,
    server_privkey: &[u8; 32],
) -> Result<(NoiseReader<R>, NoiseWriter<W>), String>
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let params: NoiseParams = DNSTT_NOISE_PATTERN
        .parse()
        .map_err(|e| format!("Invalid noise params: {e}"))?;
    let mut hs = Builder::new(params)
        .prologue(DNSTT_NOISE_PROLOGUE)
        .local_private_key(server_privkey)
        .build_responder()
        .map_err(|e| format!("Noise responder init failed: {e}"))?;

    // -> e, es
    let msg1 = read_framed(&mut reader).await?;
    let mut payload = vec![0u8; msg1.len()];
    let p_len = hs
        .read_message(&msg1, &mut payload)
        .map_err(|e| format!("Noise server read msg1 error: {e}"))?;
    if p_len != 0 {
        return Err("Unexpected non-empty client handshake payload".to_string());
    }

    // <- e, ee
    let mut msg2 = vec![0u8; 128];
    let n = hs
        .write_message(&[], &mut msg2)
        .map_err(|e| format!("Noise server write msg2 error: {e}"))?;
    write_framed(&mut writer, &msg2[..n]).await?;

    let state = Arc::new(
        hs.into_stateless_transport_mode()
            .map_err(|e| format!("Noise server transport mode error: {e}"))?,
    );
    Ok((
        NoiseReader {
            inner: reader,
            state: state.clone(),
            nonce: 0,
            pending: Vec::new(),
            pending_pos: 0,
        },
        NoiseWriter {
            inner: writer,
            state,
            nonce: 0,
        },
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn noise_nk_handshake_and_full_duplex() {
        let kp = generate_keypair().unwrap();
        let (c_stream, s_stream) = tokio::io::duplex(65536);
        let (cr, cw) = tokio::io::split(c_stream);
        let (sr, sw) = tokio::io::split(s_stream);

        let pubkey = kp.public;
        let privkey = kp.private;
        let client_fut = client_handshake(cr, cw, &pubkey);
        let server_fut = server_handshake(sr, sw, &privkey);
        let (c_res, s_res) = tokio::join!(client_fut, server_fut);
        let (mut c_r, mut c_w) = c_res.unwrap();
        let (mut s_r, mut s_w) = s_res.unwrap();

        let msg = vec![0x5Au8; 10_000];
        c_w.write_all_encrypted(&msg).await.unwrap();
        let mut got = vec![0u8; msg.len()];
        s_r.read_exact_bytes(&mut got).await.unwrap();
        assert_eq!(got, msg);

        let reply = b"dnstt noise ok!";
        s_w.write_all_encrypted(reply).await.unwrap();
        let mut got_reply = vec![0u8; reply.len()];
        c_r.read_exact_bytes(&mut got_reply).await.unwrap();
        assert_eq!(&got_reply, reply);
    }
}
