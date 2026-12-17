#ifndef AUTOLUA2_LUA_CRYPTO_H
#define AUTOLUA2_LUA_CRYPTO_H

#include <cstdint>
#include <string>

namespace autolua {
namespace crypto {

/**
 * Checks whether a buffer begins with the AL2E v1 encrypted script envelope ("AL2E\x01").
 */
bool isEncryptedEnvelope(const uint8_t* data, size_t size);

/**
 * Encrypts Lua source or stripped bytecode into the AL2E v1 envelope using RFC 8439 ChaCha20
 * with a masked 64-bit FNV-1a integrity tag (18-byte header + N-byte body + 8-byte tag).
 */
bool encryptEnvelope(const uint8_t* plain, size_t size, const uint8_t nonce[12],
                     uint8_t flags, std::string& out);

/**
 * If `data` carries an AL2E v1 envelope, decrypts and verifies it in memory, replacing `data`
 * with the plaintext bytes. Plaintext is never written to disk.
 * Returns true if decrypted successfully (or if `data` was not encrypted).
 * Returns false if `data` has the AL2E header but is truncated, corrupted, or fails tag check.
 */
bool decryptIfNeeded(std::string& data, bool* outWasEncrypted = nullptr, bool* outIsBytecode = nullptr);

} // namespace crypto
} // namespace autolua

#endif // AUTOLUA2_LUA_CRYPTO_H
