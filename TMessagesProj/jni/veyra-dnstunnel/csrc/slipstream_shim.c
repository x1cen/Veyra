#include <arpa/inet.h>
#include <netinet/in.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#include "picoquic.h"
#include "picoquic_internal.h"
#include "picotls.h"
#include "picotls/openssl.h"

#include <openssl/bio.h>
#include <openssl/bn.h>
#include <openssl/ec.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/sha.h>
#include <openssl/x509.h>

#define VEYRA_MAX_PINNED_CERTS 16

typedef struct veyra_pq_callbacks {
    void* user_data;
    void (*on_ready)(void* user_data);
    void (*on_close)(void* user_data, uint64_t app_err, uint64_t local_err, uint64_t remote_err);
    void (*on_stream_data)(
        void* user_data,
        uint64_t stream_id,
        const uint8_t* data,
        size_t len,
        int is_fin);
    void (*on_stream_reset)(void* user_data, uint64_t stream_id);
    void (*on_stop_sending)(void* user_data, uint64_t stream_id);
    void (*on_prepare_to_send)(
        void* user_data,
        uint64_t stream_id,
        void* send_ctx,
        size_t max_len);
    void (*on_path_event)(void* user_data, uint64_t unique_path_id, int event_kind);
} veyra_pq_callbacks_t;

typedef struct veyra_pinned_verifier {
    ptls_openssl_verify_certificate_t base;
    ptls_openssl_override_verify_certificate_t override_cb;
    uint8_t pins[VEYRA_MAX_PINNED_CERTS][32];
    size_t pin_count;
} veyra_pinned_verifier_t;

typedef struct veyra_pq_ctx {
    picoquic_quic_t* quic;
    picoquic_cnx_t* cnx;
    veyra_pq_callbacks_t cbs;
    uint32_t client_mtu;
    int is_server;
    int is_ready;
    int is_closed;
    uint8_t* server_cert_der;
    size_t server_cert_der_len;
} veyra_pq_ctx_t;

static void fill_sockaddr(
    int is_v6,
    const uint8_t* ip,
    uint16_t port,
    struct sockaddr_storage* out)
{
    memset(out, 0, sizeof(*out));
    if (is_v6) {
        struct sockaddr_in6* s6 = (struct sockaddr_in6*)out;
        s6->sin6_family = AF_INET6;
        s6->sin6_port = htons(port);
        if (ip != NULL) {
            memcpy(&s6->sin6_addr, ip, 16);
        }
    } else {
        struct sockaddr_in* s4 = (struct sockaddr_in*)out;
        s4->sin_family = AF_INET;
        s4->sin_port = htons(port);
        if (ip != NULL) {
            memcpy(&s4->sin_addr, ip, 4);
        }
    }
}

static void extract_sockaddr(
    const struct sockaddr_storage* ss,
    int* out_is_v6,
    uint8_t* out_ip,
    uint16_t* out_port)
{
    if (ss->ss_family == AF_INET6) {
        const struct sockaddr_in6* s6 = (const struct sockaddr_in6*)ss;
        *out_is_v6 = 1;
        memcpy(out_ip, &s6->sin6_addr, 16);
        *out_port = ntohs(s6->sin6_port);
    } else if (ss->ss_family == AF_INET) {
        const struct sockaddr_in* s4 = (const struct sockaddr_in*)ss;
        *out_is_v6 = 0;
        memset(out_ip, 0, 16);
        memcpy(out_ip, &s4->sin_addr, 4);
        *out_port = ntohs(s4->sin_port);
    } else {
        *out_is_v6 = 0;
        memset(out_ip, 0, 16);
        *out_port = 0;
    }
}

static int hex_nibble(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int parse_hex_sha256(const char* text, size_t len, uint8_t out[32])
{
    uint8_t hex_chars[64];
    size_t count = 0;
    for (size_t i = 0; i < len; i++) {
        char c = text[i];
        if (c == ':' || c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            continue;
        }
        int nib = hex_nibble(c);
        if (nib < 0) {
            return -1;
        }
        if (count >= 64) {
            return -1;
        }
        hex_chars[count++] = (uint8_t)nib;
    }
    if (count != 64) {
        return -1;
    }
    for (size_t i = 0; i < 32; i++) {
        out[i] = (uint8_t)((hex_chars[i * 2] << 4) | hex_chars[i * 2 + 1]);
    }
    return 0;
}

static int pinned_cert_override_cb(
    ptls_openssl_override_verify_certificate_t* _self,
    ptls_t* tls,
    int ret,
    int ossl_ret,
    X509* cert,
    STACK_OF(X509)* chain)
{
    (void)tls;
    (void)ossl_ret;
    veyra_pinned_verifier_t* verifier = (veyra_pinned_verifier_t*)(
        (uint8_t*)_self - offsetof(veyra_pinned_verifier_t, override_cb));

    if (cert == NULL) {
        return PTLS_ALERT_BAD_CERTIFICATE;
    }

    uint8_t digest[32];
    unsigned int digest_len = 0;
    if (X509_digest(cert, EVP_sha256(), digest, &digest_len) == 1 && digest_len == 32) {
        for (size_t i = 0; i < verifier->pin_count; i++) {
            if (memcmp(digest, verifier->pins[i], 32) == 0) {
                return 0;
            }
        }
    }

    if (chain != NULL) {
        int n = sk_X509_num(chain);
        for (int j = 0; j < n; j++) {
            X509* c = sk_X509_value(chain, j);
            if (c != NULL && X509_digest(c, EVP_sha256(), digest, &digest_len) == 1 && digest_len == 32) {
                for (size_t i = 0; i < verifier->pin_count; i++) {
                    if (memcmp(digest, verifier->pins[i], 32) == 0) {
                        return 0;
                    }
                }
            }
        }
    }

    if (ret == 0) {
        return 0;
    }
    return PTLS_ALERT_BAD_CERTIFICATE;
}

static void dispose_pinned_verifier(ptls_verify_certificate_t* v)
{
    veyra_pinned_verifier_t* verifier = (veyra_pinned_verifier_t*)v;
    if (verifier != NULL) {
        ptls_openssl_dispose_verify_certificate(&verifier->base);
        free(verifier);
    }
}

static int install_pinned_verifier(picoquic_quic_t* quic, const char* pem_or_hex, size_t len)
{
    veyra_pinned_verifier_t* verifier =
        (veyra_pinned_verifier_t*)calloc(1, sizeof(veyra_pinned_verifier_t));
    if (verifier == NULL) {
        return -1;
    }

    X509_STORE* store = X509_STORE_new();
    if (store == NULL) {
        free(verifier);
        return -1;
    }

    BIO* bio = BIO_new_mem_buf(pem_or_hex, (int)len);
    if (bio != NULL) {
        X509* cert = NULL;
        while (verifier->pin_count < VEYRA_MAX_PINNED_CERTS &&
               (cert = PEM_read_bio_X509(bio, NULL, NULL, NULL)) != NULL) {
            unsigned int dlen = 0;
            if (X509_digest(cert, EVP_sha256(), verifier->pins[verifier->pin_count], &dlen) == 1 &&
                dlen == 32) {
                verifier->pin_count++;
            }
            X509_STORE_add_cert(store, cert);
            X509_free(cert);
        }
        BIO_free(bio);
    }

    if (verifier->pin_count == 0) {
        if (parse_hex_sha256(pem_or_hex, len, verifier->pins[0]) == 0) {
            verifier->pin_count = 1;
        }
    }

    if (verifier->pin_count == 0) {
        X509_STORE_free(store);
        free(verifier);
        return -2;
    }

    ptls_openssl_init_verify_certificate(&verifier->base, store);
    X509_STORE_free(store);
    verifier->override_cb.cb = pinned_cert_override_cb;
    verifier->base.override_callback = &verifier->override_cb;
    picoquic_set_verify_certificate_callback(quic, &verifier->base.super, dispose_pinned_verifier);
    return 0;
}

static int veyra_picoquic_cb(
    picoquic_cnx_t* cnx,
    uint64_t stream_id,
    uint8_t* bytes,
    size_t length,
    picoquic_call_back_event_t fin_or_event,
    void* callback_ctx,
    void* v_stream_ctx)
{
    (void)v_stream_ctx;
    veyra_pq_ctx_t* ctx = (veyra_pq_ctx_t*)callback_ctx;
    if (ctx == NULL) {
        return 0;
    }
    if (ctx->is_server && ctx->cnx == NULL) {
        ctx->cnx = cnx;
        cnx->no_ack_delay = 1;
    }

    switch (fin_or_event) {
    case picoquic_callback_ready:
        ctx->is_ready = 1;
        if (ctx->cbs.on_ready != NULL) {
            ctx->cbs.on_ready(ctx->cbs.user_data);
        }
        break;
    case picoquic_callback_close:
    case picoquic_callback_application_close:
    case picoquic_callback_stateless_reset:
        ctx->is_closed = 1;
        if (ctx->cbs.on_close != NULL) {
            ctx->cbs.on_close(
                ctx->cbs.user_data,
                picoquic_get_application_error(cnx),
                picoquic_get_local_error(cnx),
                picoquic_get_remote_error(cnx));
        }
        break;
    case picoquic_callback_stream_data:
        if (ctx->cbs.on_stream_data != NULL) {
            ctx->cbs.on_stream_data(ctx->cbs.user_data, stream_id, bytes, length, 0);
        }
        break;
    case picoquic_callback_stream_fin:
        if (ctx->cbs.on_stream_data != NULL) {
            ctx->cbs.on_stream_data(ctx->cbs.user_data, stream_id, bytes, length, 1);
        }
        break;
    case picoquic_callback_stream_reset:
        if (ctx->cbs.on_stream_reset != NULL) {
            ctx->cbs.on_stream_reset(ctx->cbs.user_data, stream_id);
        }
        break;
    case picoquic_callback_stop_sending:
        if (ctx->cbs.on_stop_sending != NULL) {
            ctx->cbs.on_stop_sending(ctx->cbs.user_data, stream_id);
        }
        break;
    case picoquic_callback_prepare_to_send:
        if (ctx->cbs.on_prepare_to_send != NULL) {
            ctx->cbs.on_prepare_to_send(ctx->cbs.user_data, stream_id, (void*)bytes, length);
        }
        break;
    case picoquic_callback_path_available:
        if (ctx->cbs.on_path_event != NULL) {
            ctx->cbs.on_path_event(ctx->cbs.user_data, stream_id, 1);
        }
        break;
    case picoquic_callback_path_suspended:
        if (ctx->cbs.on_path_event != NULL) {
            ctx->cbs.on_path_event(ctx->cbs.user_data, stream_id, 2);
        }
        break;
    case picoquic_callback_path_deleted:
        if (ctx->cbs.on_path_event != NULL) {
            ctx->cbs.on_path_event(ctx->cbs.user_data, stream_id, 3);
        }
        break;
    default:
        break;
    }

    return 0;
}

uint64_t veyra_pq_current_time(void)
{
    return picoquic_current_time();
}

veyra_pq_ctx_t* veyra_pq_create_client(
    const char* alpn,
    const char* sni,
    uint32_t client_mtu,
    uint32_t recv_mtu,
    const char* cc_name,
    uint64_t keep_alive_ms,
    uint64_t idle_timeout_ms,
    int multipath_paths,
    int peer_is_v6,
    const uint8_t* peer_ip,
    uint16_t peer_port,
    int primary_authoritative,
    const char* pinned_cert_pem,
    size_t pinned_cert_len,
    const veyra_pq_callbacks_t* cbs,
    int* out_err)
{
    if (out_err != NULL) {
        *out_err = 0;
    }
    veyra_pq_ctx_t* ctx = (veyra_pq_ctx_t*)calloc(1, sizeof(veyra_pq_ctx_t));
    if (ctx == NULL) {
        if (out_err != NULL) *out_err = -1;
        return NULL;
    }
    if (cbs != NULL) {
        ctx->cbs = *cbs;
    }
    ctx->client_mtu = client_mtu;
    ctx->is_server = 0;

    uint64_t now = picoquic_current_time();
    picoquic_quic_t* quic = picoquic_create(
        1,
        NULL,
        NULL,
        NULL,
        alpn,
        veyra_picoquic_cb,
        ctx,
        NULL,
        NULL,
        NULL,
        now,
        NULL,
        NULL,
        NULL,
        0);
    if (quic == NULL) {
        free(ctx);
        if (out_err != NULL) *out_err = -2;
        return NULL;
    }

    picoquic_enforce_client_only(quic, 1);

    // Certificate verification: pinned cert/fingerprint if provided, otherwise null verifier
    // (Slipstream servers commonly use self-signed certs with fixed SNI).
    if (pinned_cert_pem != NULL && pinned_cert_len > 0) {
        int verr = install_pinned_verifier(quic, pinned_cert_pem, pinned_cert_len);
        if (verr != 0) {
            picoquic_free(quic);
            free(ctx);
            if (out_err != NULL) *out_err = -3;
            return NULL;
        }
    } else {
        picoquic_set_null_verifier(quic);
    }

    // Congestion control: BBR (default) or DCUBIC.
    if (cc_name != NULL && strcmp(cc_name, "dcubic") == 0) {
        picoquic_set_default_congestion_algorithm(quic, picoquic_dcubic_algorithm);
    } else if (cc_name != NULL && strcmp(cc_name, "cubic") == 0) {
        picoquic_set_default_congestion_algorithm(quic, picoquic_cubic_algorithm);
    } else {
        picoquic_set_default_congestion_algorithm(quic, picoquic_bbr_algorithm);
    }

    if (multipath_paths > 1) {
        picoquic_set_default_multipath_option(quic, 1);
        picoquic_enable_path_callbacks_default(quic, 1);
    }

    // Transport parameters matching Slipstream wire constraints.
    picoquic_tp_t tp;
    picoquic_init_transport_parameters(&tp, 1);
    tp.initial_max_data = 8u * 1024u * 1024u;
    tp.initial_max_stream_data_bidi_local = 1024u * 1024u;
    tp.initial_max_stream_data_bidi_remote = 1024u * 1024u;
    tp.initial_max_stream_data_uni = 256u * 1024u;
    tp.initial_max_stream_id_bidir = 256;
    tp.initial_max_stream_id_unidir = 32;
    tp.max_idle_timeout = (idle_timeout_ms >= 5000) ? idle_timeout_ms : 60000;
    tp.max_packet_size = (recv_mtu >= PICOQUIC_ENFORCED_INITIAL_MTU) ? recv_mtu : 1200;
    tp.active_connection_id_limit = PICOQUIC_NB_PATH_TARGET;
    if (multipath_paths > 1) {
        int max_pid = multipath_paths;
        if (max_pid > PICOQUIC_NB_PATH_TARGET - 1) {
            max_pid = PICOQUIC_NB_PATH_TARGET - 1;
        }
        tp.is_multipath_enabled = 1;
        tp.initial_max_path_id = (uint64_t)max_pid;
    }
    picoquic_set_default_tp(quic, &tp);

    // Outbound client MTU is derived from domain length; server replies use larger TXT MTU.
    picoquic_set_mtu_max(quic, tp.max_packet_size);
    picoquic_set_initial_send_mtu(quic, client_mtu, client_mtu);
    picoquic_set_default_pmtud_policy(quic, picoquic_pmtud_blocked);
    picoquic_set_default_padding(quic, 0, 0);
    picoquic_set_stream_data_consumption_mode(quic, 1);

    struct sockaddr_storage peer_ss;
    fill_sockaddr(peer_is_v6, peer_ip, peer_port, &peer_ss);

    picoquic_cnx_t* cnx = picoquic_create_cnx(
        quic,
        picoquic_null_connection_id,
        picoquic_null_connection_id,
        (struct sockaddr*)&peer_ss,
        now,
        0,
        sni,
        alpn,
        1);
    if (cnx == NULL) {
        picoquic_free(quic);
        free(ctx);
        if (out_err != NULL) *out_err = -4;
        return NULL;
    }

    picoquic_set_callback(cnx, veyra_picoquic_cb, ctx);

    if (cnx->nb_paths > 0 && cnx->path[0] != NULL) {
        cnx->path[0]->send_mtu = client_mtu;
        cnx->path[0]->slipstream_path_mode = primary_authoritative ? 2 : 1;
        cnx->path[0]->slipstream_no_ack_delay = primary_authoritative ? 1 : 0;
    }

    if (keep_alive_ms > 0) {
        picoquic_enable_keep_alive(cnx, keep_alive_ms * 1000u);
    }

    if (picoquic_start_client_cnx(cnx) != 0) {
        picoquic_free(quic);
        free(ctx);
        if (out_err != NULL) *out_err = -5;
        return NULL;
    }

    ctx->quic = quic;
    ctx->cnx = cnx;
    return ctx;
}

int veyra_pq_probe_path(
    veyra_pq_ctx_t* ctx,
    int peer_is_v6,
    const uint8_t* peer_ip,
    uint16_t peer_port,
    int local_is_v6,
    const uint8_t* local_ip,
    uint16_t local_port,
    int authoritative,
    uint64_t now_us)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return -1;
    }
    struct sockaddr_storage peer_ss;
    struct sockaddr_storage local_ss;
    fill_sockaddr(peer_is_v6, peer_ip, peer_port, &peer_ss);
    fill_sockaddr(local_is_v6, local_ip, local_port, &local_ss);

    int path_id = -1;
    int ret = picoquic_probe_new_path_ex(
        ctx->cnx,
        (const struct sockaddr*)&peer_ss,
        (const struct sockaddr*)&local_ss,
        0,
        now_us,
        0,
        &path_id);
    if (ret == 0 && path_id >= 0 && path_id < ctx->cnx->nb_paths && ctx->cnx->path[path_id] != NULL) {
        ctx->cnx->path[path_id]->send_mtu = ctx->client_mtu;
        ctx->cnx->path[path_id]->slipstream_path_mode = authoritative ? 2 : 1;
        ctx->cnx->path[path_id]->slipstream_no_ack_delay = authoritative ? 1 : 0;
    }
    return (ret == 0) ? path_id : -1;
}

int veyra_pq_incoming_packet(
    veyra_pq_ctx_t* ctx,
    uint8_t* bytes,
    size_t len,
    int from_is_v6,
    const uint8_t* from_ip,
    uint16_t from_port,
    int to_is_v6,
    const uint8_t* to_ip,
    uint16_t to_port,
    uint64_t now_us)
{
    if (ctx == NULL || ctx->quic == NULL) {
        return -1;
    }
    struct sockaddr_storage from_ss;
    struct sockaddr_storage to_ss;
    fill_sockaddr(from_is_v6, from_ip, from_port, &from_ss);
    fill_sockaddr(to_is_v6, to_ip, to_port, &to_ss);

    picoquic_cnx_t* first_cnx = NULL;
    int first_path_id = -1;
    return picoquic_incoming_packet_ex(
        ctx->quic,
        bytes,
        len,
        (struct sockaddr*)&from_ss,
        (struct sockaddr*)&to_ss,
        0,
        0,
        &first_cnx,
        &first_path_id,
        now_us);
}

int veyra_pq_prepare_next_packet(
    veyra_pq_ctx_t* ctx,
    uint64_t now_us,
    uint8_t* out_buf,
    size_t out_cap,
    size_t* out_len,
    size_t* out_msg_size,
    int* out_to_is_v6,
    uint8_t* out_to_ip,
    uint16_t* out_to_port,
    int enable_gso)
{
    if (ctx == NULL || ctx->quic == NULL || out_buf == NULL || out_len == NULL) {
        return -1;
    }
    *out_len = 0;
    if (out_msg_size != NULL) {
        *out_msg_size = 0;
    }

    struct sockaddr_storage addr_to;
    struct sockaddr_storage addr_from;
    memset(&addr_to, 0, sizeof(addr_to));
    memset(&addr_from, 0, sizeof(addr_from));
    int if_index = 0;
    picoquic_connection_id_t log_cid;
    memset(&log_cid, 0, sizeof(log_cid));
    picoquic_cnx_t* last_cnx = NULL;

    size_t send_len = 0;
    size_t msg_size = 0;
    size_t cap = out_cap;
    if (!enable_gso && ctx->client_mtu >= PICOQUIC_ENFORCED_INITIAL_MTU && cap > ctx->client_mtu) {
        cap = ctx->client_mtu;
    }

    int ret = picoquic_prepare_next_packet_ex(
        ctx->quic,
        now_us,
        out_buf,
        cap,
        &send_len,
        &addr_to,
        &addr_from,
        &if_index,
        &log_cid,
        &last_cnx,
        enable_gso ? &msg_size : NULL);

    if (ret == 0 && send_len > 0) {
        *out_len = send_len;
        if (out_msg_size != NULL) {
            *out_msg_size = (enable_gso && msg_size > 0) ? msg_size : send_len;
        }
        extract_sockaddr(&addr_to, out_to_is_v6, out_to_ip, out_to_port);
    }
    return ret;
}

int64_t veyra_pq_get_next_wake_delay(
    veyra_pq_ctx_t* ctx,
    uint64_t now_us,
    int64_t delay_max_us)
{
    if (ctx == NULL || ctx->quic == NULL) {
        return delay_max_us;
    }
    return picoquic_get_next_wake_delay(ctx->quic, now_us, delay_max_us);
}

void veyra_pq_request_poll(veyra_pq_ctx_t* ctx)
{
    if (ctx != NULL && ctx->cnx != NULL) {
        ctx->cnx->is_poll_requested = 1;
    }
}

int veyra_pq_has_ready_stream(veyra_pq_ctx_t* ctx)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return 0;
    }
    return picoquic_find_ready_stream(ctx->cnx) != NULL ? 1 : 0;
}

int veyra_pq_is_flow_blocked(veyra_pq_ctx_t* ctx)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return 0;
    }
    return (ctx->cnx->flow_blocked || ctx->cnx->stream_blocked) ? 1 : 0;
}

uint32_t veyra_pq_get_rtt_ms(veyra_pq_ctx_t* ctx)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return 0;
    }
    picoquic_path_quality_t q;
    memset(&q, 0, sizeof(q));
    picoquic_get_default_path_quality(ctx->cnx, &q);
    return (uint32_t)(q.rtt / 1000u);
}

int veyra_pq_is_ready(veyra_pq_ctx_t* ctx)
{
    return (ctx != NULL && ctx->is_ready) ? 1 : 0;
}

int veyra_pq_is_closed(veyra_pq_ctx_t* ctx)
{
    if (ctx == NULL || ctx->is_closed || ctx->cnx == NULL) {
        return 1;
    }
    picoquic_state_enum st = picoquic_get_cnx_state(ctx->cnx);
    return (st == picoquic_state_disconnected || st == picoquic_state_draining) ? 1 : 0;
}

int veyra_pq_mark_active_stream(veyra_pq_ctx_t* ctx, uint64_t stream_id, int is_active)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return -1;
    }
    return picoquic_mark_active_stream(ctx->cnx, stream_id, is_active, NULL);
}

uint8_t* veyra_pq_provide_stream_data(
    void* send_ctx,
    size_t nb_bytes,
    int is_fin,
    int is_still_active)
{
    return picoquic_provide_stream_data_buffer(send_ctx, nb_bytes, is_fin, is_still_active);
}

int veyra_pq_add_to_stream(
    veyra_pq_ctx_t* ctx,
    uint64_t stream_id,
    const uint8_t* data,
    size_t len,
    int set_fin)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return -1;
    }
    return picoquic_add_to_stream(ctx->cnx, stream_id, data, len, set_fin);
}

int veyra_pq_stream_data_consumed(veyra_pq_ctx_t* ctx, uint64_t stream_id, uint64_t new_offset)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return -1;
    }
    return picoquic_stream_data_consumed(ctx->cnx, stream_id, new_offset);
}

int veyra_pq_reset_stream(veyra_pq_ctx_t* ctx, uint64_t stream_id, uint64_t err_code)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return -1;
    }
    return picoquic_reset_stream(ctx->cnx, stream_id, err_code);
}

int veyra_pq_stop_sending(veyra_pq_ctx_t* ctx, uint64_t stream_id, uint64_t err_code)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return -1;
    }
    return picoquic_stop_sending(ctx->cnx, stream_id, err_code);
}

int veyra_pq_close(veyra_pq_ctx_t* ctx, uint64_t app_err)
{
    if (ctx == NULL || ctx->cnx == NULL) {
        return 0;
    }
    return picoquic_close(ctx->cnx, app_err);
}

void veyra_pq_free(veyra_pq_ctx_t* ctx)
{
    if (ctx == NULL) {
        return;
    }
    if (ctx->quic != NULL) {
        picoquic_free(ctx->quic);
        ctx->quic = NULL;
    }
    if (ctx->server_cert_der != NULL) {
        free(ctx->server_cert_der);
        ctx->server_cert_der = NULL;
    }
    free(ctx);
}

/*
 * In-memory self-signed ECDSA P-256 test server context (used exclusively by unit/loopback tests).
 */
veyra_pq_ctx_t* veyra_pq_create_test_server(
    const char* alpn,
    uint32_t server_mtu,
    const veyra_pq_callbacks_t* cbs,
    char* out_cert_pem,
    size_t out_cert_pem_cap)
{
    veyra_pq_ctx_t* ctx = (veyra_pq_ctx_t*)calloc(1, sizeof(veyra_pq_ctx_t));
    if (ctx == NULL) {
        return NULL;
    }
    if (cbs != NULL) {
        ctx->cbs = *cbs;
    }
    ctx->client_mtu = server_mtu;
    ctx->is_server = 1;

    EVP_PKEY* pkey = EVP_EC_gen("P-256");
    if (pkey == NULL) {
        free(ctx);
        return NULL;
    }

    X509* x509 = X509_new();
    if (x509 == NULL) {
        EVP_PKEY_free(pkey);
        free(ctx);
        return NULL;
    }
    X509_set_version(x509, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(x509), 1);
    X509_gmtime_adj(X509_get_notBefore(x509), -3600);
    X509_gmtime_adj(X509_get_notAfter(x509), 86400L * 365L);
    X509_set_pubkey(x509, pkey);
    X509_NAME* name = X509_get_subject_name(x509);
    X509_NAME_add_entry_by_txt(
        name, "CN", MBSTRING_ASC, (const unsigned char*)"test.example.com", -1, -1, 0);
    X509_set_issuer_name(x509, name);
    if (X509_sign(x509, pkey, EVP_sha256()) == 0) {
        X509_free(x509);
        EVP_PKEY_free(pkey);
        free(ctx);
        return NULL;
    }

    // Optionally export PEM cert so tests can exercise pinned_cert_pem verification.
    if (out_cert_pem != NULL && out_cert_pem_cap > 0) {
        out_cert_pem[0] = '\0';
        BIO* mem = BIO_new(BIO_s_mem());
        if (mem != NULL) {
            if (PEM_write_bio_X509(mem, x509) == 1) {
                BUF_MEM* bptr = NULL;
                BIO_get_mem_ptr(mem, &bptr);
                if (bptr != NULL && bptr->length + 1 <= out_cert_pem_cap) {
                    memcpy(out_cert_pem, bptr->data, bptr->length);
                    out_cert_pem[bptr->length] = '\0';
                }
            }
            BIO_free(mem);
        }
    }

    int der_len = i2d_X509(x509, NULL);
    if (der_len <= 0) {
        X509_free(x509);
        EVP_PKEY_free(pkey);
        free(ctx);
        return NULL;
    }

    uint8_t* cert_der = (uint8_t*)malloc((size_t)der_len);
    if (cert_der == NULL) {
        X509_free(x509);
        EVP_PKEY_free(pkey);
        free(ctx);
        return NULL;
    }
    uint8_t* p1 = cert_der;
    i2d_X509(x509, &p1);
    X509_free(x509);

    uint64_t now = picoquic_current_time();
    picoquic_quic_t* quic = picoquic_create(
        8,
        NULL,
        NULL,
        NULL,
        alpn,
        veyra_picoquic_cb,
        ctx,
        NULL,
        NULL,
        NULL,
        now,
        NULL,
        NULL,
        NULL,
        0);
    if (quic == NULL) {
        free(cert_der);
        EVP_PKEY_free(pkey);
        free(ctx);
        return NULL;
    }

    ptls_iovec_t* certs = (ptls_iovec_t*)malloc(sizeof(ptls_iovec_t));
    ptls_openssl_sign_certificate_t* signer =
        (ptls_openssl_sign_certificate_t*)calloc(1, sizeof(ptls_openssl_sign_certificate_t));
    if (certs == NULL || signer == NULL) {
        free(certs);
        free(signer);
        picoquic_free(quic);
        free(cert_der);
        EVP_PKEY_free(pkey);
        free(ctx);
        return NULL;
    }
    certs[0] = ptls_iovec_init(cert_der, (size_t)der_len);
    picoquic_set_tls_certificate_chain(quic, certs, 1);
    int sign_ret = ptls_openssl_init_sign_certificate(signer, pkey);
    EVP_PKEY_free(pkey);
    if (sign_ret != 0) {
        free(signer);
        picoquic_free(quic);
        free(ctx);
        return NULL;
    }
    ((ptls_context_t*)quic->tls_master_ctx)->sign_certificate = &signer->super;

    picoquic_enforce_client_only(quic, 0);
    picoquic_set_default_multipath_option(quic, 1);
    picoquic_set_mtu_max(quic, server_mtu);
    picoquic_set_initial_send_mtu(quic, server_mtu, server_mtu);
    picoquic_set_default_pmtud_policy(quic, picoquic_pmtud_blocked);
    picoquic_set_default_padding(quic, 0, 0);

    ctx->quic = quic;
    return ctx;
}
