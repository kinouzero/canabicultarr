#include "canabicultarr.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int32_t cancel(void *context) {
    int *remaining = context;
    return --*remaining <= 0;
}

static void check_result(char *result, const char *expected) {
    if (!result || !strstr(result, expected)) {
        fprintf(stderr, "Expected %s, received %s\n", expected, result ? result : "(null)");
        cana_v1_free(result);
        exit(EXIT_FAILURE);
    }
    cana_v1_free(result);
}

static void expect(const char *directory, const char *request, int checkpoint,
                   const char *expected) {
    check_result(cana_v1_execute(directory, request, checkpoint ? cancel : NULL, &checkpoint), expected);
}

int main(int argc, char **argv) {
    if (argc != 3) return EXIT_FAILURE;
    const char *create = "{\"operation\":\"createSite\",\"name\":\"  Café  \"}";
    const char *list = "{\"operation\":\"listSites\"}";
    expect("relative", list, 0, "invalidRequest");
    expect(argv[1], "\xff", 0, "invalidRequest");
    expect(argv[1], "{", 0, "invalidRequest");
    expect(argv[1], "{\"operation\":\"unknown\"}", 0, "invalidRequest");
    expect(argv[1], list, 1, "cancelled");
    expect(argv[1], create, 3, "cancelled");
    expect(argv[1], list, 0, "\"data\":[]");
    expect(argv[1], create, 0, "\"status\":201");
    expect(argv[1], list, 0, "\"name\":\"Café\"");
    expect(argv[1], create, 0, "locations.errors.nameTaken");
    expect(argv[2], list, 0, "\"data\":[]");
    const char *remote = "server:32c98011-2796-4256-9f62-ce7a9879e0ca:faabdeda-474d-4843-bced-06cf4b3b40e2";
    check_result(cana_v1_profile(argv[1], "", list, NULL, 0, NULL, NULL), "invalidProfile");
    check_result(cana_v1_profile(argv[1], "../", list, NULL, 0, NULL, NULL), "invalidProfile");
    check_result(cana_v1_profile(argv[1], remote, list, NULL, 0, NULL, NULL), "\"data\":[]");
    check_result(cana_v1_profile(argv[1], remote, create, NULL, 0, NULL, NULL), "\"status\":201");
    check_result(cana_v1_profile(argv[1], remote, list, NULL, 0, NULL, NULL), "\"name\":\"Café\"");
    check_result(cana_v1_profile(argv[1], NULL, list, NULL, 4, NULL, NULL), "invalidMedia");
    const uint8_t sample[] = {0xff, 0xd8, 0xff, 0xff, 0xd9};
    if (cana_v1_connection_photo(argv[1], list, NULL, 5) != NULL ||
        cana_v1_connection_photo(argv[1], list, sample, 2097153) != NULL) return EXIT_FAILURE;
    check_result(cana_v1_connection_photo(argv[1], list, sample, sizeof(sample)), "invalidRequest");
    cana_v1_free(NULL);
    puts("C ABI passed: errors, cancellation, rollback, persistence, isolation");
    return EXIT_SUCCESS;
}
