#ifndef CANABICULTARR_H
#define CANABICULTARR_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef int32_t (*cana_cancelled)(void *context);

/*
 * Synchronous. Call on a worker, serially per profile. Pass a private absolute
 * directory (4 KiB) and a NUL-terminated UTF-8 request (32 KiB).
 * The optional callback runs on
 * this thread, must not reenter the engine, and returns nonzero to cancel.
 * Inputs are borrowed until return. Free every non-null JSON response once.
 */
char *cana_v1_execute(const char *profile_dir, const char *request,
                      cana_cancelled cancelled, void *context);
/* A null profile selects the original standalone profile. The host may instead
 * pass local:<uuid> or server:<uuid>:<account-uuid>. Attachment bytes are
 * borrowed until return. Use NULL and 0 for calls without a file. */
char *cana_v1_profile(const char *root, const char *profile, const char *request,
                      const uint8_t *attachment, int32_t size,
                      cana_cancelled cancelled, void *context);
/* Call on a worker. Network requests may block. Session JSON is for the host
 * keychain only. Never log the request or response. Free with cana_v1_free. */
char *cana_v1_connection(const char *root, const char *request);
/* For refresh with addPhoto, maintenance or watering. The file is borrowed
 * until return (1 byte to 2 MiB). Only plant actions also accept a PDF. */
char *cana_v1_connection_photo(const char *root, const char *request,
                               const uint8_t *photo, int32_t size);
/* Shared site. Windows and other hosts supply the site independently of the
 * request. Set local_control to 0 for every gateway request and 1 only for
 * trusted local UI actions. Never log the JSON (64 KiB input limit). */
char *cana_v1_host(const char *root, const char *site, int32_t local_control,
                   const char *request);
/* Local UI only. Use a private, absolute file path, new for export. The
 * request may contain a password. Never log it or expose it to a gateway.
 * "verify" checks a file in isolation and returns restore totals without opening the profile. */
char *cana_v1_backup(const char *profile_dir, const char *archive, const char *request,
                     cana_cancelled cancelled, void *context);
/* Local analysis of tightly packed RGBA8 pixels, up to 1280 by 1280.
 * Only trichome analysis (analyze_heads == 1) is supported. Free with cana_v1_free. */
char *cana_v1_image(const uint8_t *rgba, int32_t size, int32_t width, int32_t height, int32_t analyze_heads);

/* Use the signal and reference captured together for one source and unit.
 * A non-finite result means that the estimate is unavailable. */
double cana_v1_estimate(double signal, double baseline, double reference);

/* On demand, on a worker. Checks the latest stable public release. The installed
 * version stays local. Free the JSON result with cana_v1_free. */
char *cana_v1_check_update(const char *installed_version);

/* Local Bluetooth only. Free the channel list with cana_v1_free. A value is
 * one or two borrowed GATT bytes. Invalid or unsupported readings return NaN. */
char *cana_v1_ble_channels(void);
double cana_v1_ble_value(int32_t characteristic, const uint8_t *value, int32_t size);
void cana_v1_free(char *response);

#ifdef __cplusplus
}
#endif

#endif
