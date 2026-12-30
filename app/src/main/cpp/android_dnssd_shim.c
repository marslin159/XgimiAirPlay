/**
 * Android DNS-SD backend implementing UxPlay's dnssd_private_* and dnssd_register_* APIs.
 *
 * UxPlay's own lib/dnssd.c handles dnssd_init/destroy/features/pk; this file provides the
 * Android backend that generates newline-delimited key=value TXT records for Android's
 * NsdManager (MdnsAdvertiser.java) without requiring desktop Avahi or mDNSResponder.
 */

#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdint.h>
#include <android/log.h>

#include "dnssd.h"
#include "dnssdint.h"

#define LOG_TAG "XgimiDnssdShim"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    dnssd_t *pub;
    uint16_t airplay_port;
    uint16_t raop_port;
    char airplay_txt[1024];
    char raop_txt[1024];
} android_dnssd_priv_t;

static void format_hw_addr_colon(const char *hw, int len, char *out, size_t out_size) {
    unsigned char b[6] = {0};
    for (int i = 0; i < 6 && i < len; i++) {
        b[i] = (unsigned char) hw[i];
    }
    snprintf(out, out_size, "%02X:%02X:%02X:%02X:%02X:%02X",
             b[0], b[1], b[2], b[3], b[4], b[5]);
}

static void rebuild_txt_records(dnssd_t *dnssd) {
    if (!dnssd || !dnssd->dnssd_private) return;
    android_dnssd_priv_t *priv = (android_dnssd_priv_t *) dnssd->dnssd_private;

    char dev_id[18];
    format_hw_addr_colon(dnssd->hw_addr, dnssd->hw_addr_len, dev_id, sizeof(dev_id));

    char feat_str[32];
    if (dnssd->features2 != 0) {
        snprintf(feat_str, sizeof(feat_str), "0x%X,0x%X", dnssd->features1, dnssd->features2);
    } else {
        snprintf(feat_str, sizeof(feat_str), "0x%X", dnssd->features1);
    }

    const char *flags = (dnssd->pin_pw != 0) ? "0x44" : AIRPLAY_FLAGS;
    const char *sf = (dnssd->pin_pw != 0) ? "0x44" : RAOP_SF;
    const char *pk = (dnssd->pk != NULL && dnssd->pk[0] != '\0')
            ? dnssd->pk
            : "b07727d6f6cd6e08b58ede525ec3cdeaa252ad9f683feb212ef8a205246554e7";

    snprintf(priv->airplay_txt, sizeof(priv->airplay_txt),
             "deviceid=%s\n"
             "features=%s\n"
             "flags=%s\n"
             "model=%s\n"
             "pi=%s\n"
             "pk=%s\n"
             "srcvers=%s\n"
             "vv=%s\n",
             dev_id,
             feat_str,
             flags,
             GLOBAL_MODEL,
             AIRPLAY_PI,
             pk,
             AIRPLAY_SRCVERS,
             AIRPLAY_VV);

    snprintf(priv->raop_txt, sizeof(priv->raop_txt),
             "txtvers=%s\n"
             "ch=%s\n"
             "cn=%s\n"
             "da=%s\n"
             "et=%s\n"
             "md=%s\n"
             "pw=false\n"
             "sv=%s\n"
             "sr=%s\n"
             "ss=%s\n"
             "tp=%s\n"
             "vn=%s\n"
             "vs=%s\n"
             "am=%s\n"
             "sf=%s\n"
             "ft=%s\n"
             "pk=%s\n"
             "vv=%s\n",
             RAOP_TXTVERS,
             RAOP_CH,
             RAOP_CN,
             RAOP_DA,
             RAOP_ET,
             RAOP_MD,
             RAOP_SV,
             RAOP_SR,
             RAOP_SS,
             RAOP_TP,
             RAOP_VN,
             RAOP_VS,
             GLOBAL_MODEL,
             sf,
             feat_str,
             pk,
             RAOP_VV);
}

void *dnssd_private_init(dnssd_t *dnssd_public, int *error) {
    if (error) *error = DNSSD_ERROR_NOERROR;
    android_dnssd_priv_t *priv = (android_dnssd_priv_t *) calloc(1, sizeof(android_dnssd_priv_t));
    if (!priv) {
        if (error) *error = DNSSD_ERROR_OUTOFMEM;
        return NULL;
    }
    priv->pub = dnssd_public;
    return priv;
}

void dnssd_private_destroy(void *dnssd_private) {
    free(dnssd_private);
}

void dnssd_private_unregister(void *dnssd_private) {
    (void) dnssd_private;
}

void dnssd_error_text(int *error, const char *appname) {
    LOGE("DNS-SD error %d in %s", error ? *error : -1, appname ? appname : "XgimiAirPlay");
}

int dnssd_register_raop(dnssd_t *dnssd, unsigned short port) {
    if (!dnssd || !dnssd->dnssd_private) return -1;
    android_dnssd_priv_t *priv = (android_dnssd_priv_t *) dnssd->dnssd_private;
    priv->raop_port = port;
    rebuild_txt_records(dnssd);
    LOGI("Prepared Android RAOP mDNS TXT on port %u", port);
    return 0;
}

int dnssd_register_airplay(dnssd_t *dnssd, unsigned short port) {
    if (!dnssd || !dnssd->dnssd_private) return -1;
    android_dnssd_priv_t *priv = (android_dnssd_priv_t *) dnssd->dnssd_private;
    priv->airplay_port = port;
    rebuild_txt_records(dnssd);
    LOGI("Prepared Android AirPlay mDNS TXT on port %u", port);
    return 0;
}

void dnssd_unregister_raop(dnssd_t *dnssd) {
    (void) dnssd;
}

void dnssd_unregister_airplay(dnssd_t *dnssd) {
    (void) dnssd;
}

const char *dnssd_get_raop_txt(dnssd_t *dnssd, int *length) {
    if (!dnssd || !dnssd->dnssd_private) {
        if (length) *length = 0;
        return "";
    }
    rebuild_txt_records(dnssd);
    android_dnssd_priv_t *priv = (android_dnssd_priv_t *) dnssd->dnssd_private;
    if (length) *length = (int) strlen(priv->raop_txt);
    return priv->raop_txt;
}

const char *dnssd_get_airplay_txt(dnssd_t *dnssd, int *length) {
    if (!dnssd || !dnssd->dnssd_private) {
        if (length) *length = 0;
        return "";
    }
    rebuild_txt_records(dnssd);
    android_dnssd_priv_t *priv = (android_dnssd_priv_t *) dnssd->dnssd_private;
    if (length) *length = (int) strlen(priv->airplay_txt);
    return priv->airplay_txt;
}

int dnssd_get_service_fd(dnssd_t *dnssd, int service) {
    (void) dnssd;
    (void) service;
    return -1;
}

int dnssd_process_service(dnssd_t *dnssd, int service) {
    (void) dnssd;
    (void) service;
    return 0;
}
