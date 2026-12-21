#include <stdint.h>

int submarine_xwing_generate(uint8_t *out, int capacity);
int submarine_xwing_public(uint8_t *key, int keySize, uint8_t *out, int capacity);
int submarine_xwing_check(uint8_t *key, int keySize);
int submarine_xwing_crypt(int encrypt, uint8_t *key, int keySize, uint8_t *context, int contextSize,
                         uint8_t *payload, int payloadSize, uint8_t *out, int capacity);
