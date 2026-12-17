#include "LuaCrypto.h"

#include <cstring>

namespace autolua {
namespace crypto {

namespace {

constexpr uint8_t kMagic[4] = {'A', 'L', '2', 'E'};
constexpr uint8_t kVersion = 0x01;
constexpr size_t kHeaderSize = 18; // 4 magic + 1 ver + 1 flags + 12 nonce
constexpr size_t kTagSize = 8;

constexpr uint8_t kSeedA[32] = {
    0x91, 0x3A, 0xF4, 0x18, 0x6C, 0xE2, 0x05, 0x7D,
    0xB8, 0x4E, 0x23, 0xA9, 0x56, 0xCF, 0x80, 0x14,
    0xD7, 0x61, 0x3B, 0xE8, 0x9A, 0x0C, 0x75, 0x42,
    0xF1, 0x2D, 0x86, 0xB3, 0x5F, 0x19, 0xC4, 0x6E,
};

constexpr uint8_t kSeedB[32] = {
    0xD3, 0x76, 0xC6, 0x5D, 0x3E, 0x91, 0x64, 0x12,
    0xFC, 0x2B, 0x48, 0xDE, 0x11, 0x8A, 0xF2, 0x77,
    0x88, 0x33, 0x5E, 0x9C, 0xD5, 0x4F, 0x19, 0x26,
    0xA7, 0x69, 0xD1, 0xE4, 0x30, 0x7C, 0x82, 0x0B,
};

inline uint32_t rotl32(uint32_t v, int c) {
    return (v << c) | (v >> (32 - c));
}

inline uint32_t loadLe32(const uint8_t* p) {
    return (uint32_t)p[0] |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

inline void storeLe32(uint8_t* p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

inline void quarterRound(uint32_t& a, uint32_t& b, uint32_t& c, uint32_t& d) {
    a += b; d ^= a; d = rotl32(d, 16);
    c += d; b ^= c; b = rotl32(b, 12);
    a += b; d ^= a; d = rotl32(d, 8);
    c += d; b ^= c; b = rotl32(b, 7);
}

void chacha20Block(const uint8_t key[32], uint32_t counter, const uint8_t nonce[12], uint8_t out[64]) {
    uint32_t state[16];
    state[0] = 0x61707865u;
    state[1] = 0x3320646eu;
    state[2] = 0x79622d32u;
    state[3] = 0x6b206574u;
    for (int i = 0; i < 8; ++i) {
        state[4 + i] = loadLe32(key + i * 4);
    }
    state[12] = counter;
    state[13] = loadLe32(nonce);
    state[14] = loadLe32(nonce + 4);
    state[15] = loadLe32(nonce + 8);

    uint32_t w[16];
    std::memcpy(w, state, sizeof(w));
    for (int i = 0; i < 10; ++i) {
        quarterRound(w[0], w[4], w[8], w[12]);
        quarterRound(w[1], w[5], w[9], w[13]);
        quarterRound(w[2], w[6], w[10], w[14]);
        quarterRound(w[3], w[7], w[11], w[15]);
        quarterRound(w[0], w[5], w[10], w[15]);
        quarterRound(w[1], w[6], w[11], w[12]);
        quarterRound(w[2], w[7], w[8], w[13]);
        quarterRound(w[3], w[4], w[9], w[14]);
    }
    for (int i = 0; i < 16; ++i) {
        storeLe32(out + i * 4, w[i] + state[i]);
    }
}

void chacha20Xor(const uint8_t key[32], uint32_t initialCounter, const uint8_t nonce[12],
                 const uint8_t* in, uint8_t* out, size_t len) {
    uint8_t block[64];
    uint32_t counter = initialCounter;
    size_t offset = 0;
    while (offset < len) {
        chacha20Block(key, counter++, nonce, block);
        size_t chunk = (len - offset < 64) ? (len - offset) : 64;
        for (size_t i = 0; i < chunk; ++i) {
            out[offset + i] = in[offset + i] ^ block[i];
        }
        offset += chunk;
    }
    std::memset(block, 0, sizeof(block));
}

void deriveKey(uint8_t key[32]) {
    for (int i = 0; i < 32; ++i) {
        key[i] = (uint8_t)(kSeedA[i] ^ kSeedB[i]);
    }
}

uint64_t fnv1a64(uint64_t h, const uint8_t* data, size_t len) {
    constexpr uint64_t kPrime = 0x100000001b3ULL;
    for (size_t i = 0; i < len; ++i) {
        h ^= (uint64_t)data[i];
        h *= kPrime;
    }
    return h;
}

void computeTag(const uint8_t key[32], const uint8_t header[kHeaderSize],
                const uint8_t* plain, size_t plainLen, uint8_t outTag[kTagSize]) {
    uint64_t h = 0xcbf29ce484222325ULL;
    h = fnv1a64(h, header, kHeaderSize);
    if (plain && plainLen > 0) {
        h = fnv1a64(h, plain, plainLen);
    }
    uint8_t block0[64];
    chacha20Block(key, 0, header + 6, block0);
    for (int i = 0; i < 8; ++i) {
        uint8_t hb = (uint8_t)((h >> (i * 8)) & 0xFFu);
        outTag[i] = hb ^ block0[i];
    }
    std::memset(block0, 0, sizeof(block0));
}

} // namespace

bool isEncryptedEnvelope(const uint8_t* data, size_t size) {
    return data != nullptr && size >= 5 && std::memcmp(data, kMagic, 4) == 0 && data[4] == kVersion;
}

bool encryptEnvelope(const uint8_t* plain, size_t size, const uint8_t nonce[12],
                     uint8_t flags, std::string& out) {
    if (!nonce) return false;
    uint8_t key[32];
    deriveKey(key);
    out.resize(kHeaderSize + size + kTagSize);
    auto* dst = reinterpret_cast<uint8_t*>(out.data());
    std::memcpy(dst, kMagic, 4);
    dst[4] = kVersion;
    dst[5] = flags;
    std::memcpy(dst + 6, nonce, 12);
    if (plain && size > 0) {
        chacha20Xor(key, 1, nonce, plain, dst + kHeaderSize, size);
    }
    computeTag(key, dst, plain, size, dst + kHeaderSize + size);
    std::memset(key, 0, sizeof(key));
    return true;
}

bool decryptIfNeeded(std::string& data, bool* outWasEncrypted, bool* outIsBytecode) {
    if (outWasEncrypted) *outWasEncrypted = false;
    if (outIsBytecode) *outIsBytecode = false;
    const auto* raw = reinterpret_cast<const uint8_t*>(data.data());
    if (!isEncryptedEnvelope(raw, data.size())) {
        return true;
    }
    if (data.size() < kHeaderSize + kTagSize) {
        return false;
    }
    uint8_t header[kHeaderSize];
    std::memcpy(header, raw, kHeaderSize);
    const size_t plainLen = data.size() - kHeaderSize - kTagSize;
    uint8_t expectedTag[kTagSize];
    std::memcpy(expectedTag, raw + kHeaderSize + plainLen, kTagSize);

    uint8_t key[32];
    deriveKey(key);
    std::string plain;
    plain.resize(plainLen);
    if (plainLen > 0) {
        chacha20Xor(key, 1, header + 6, raw + kHeaderSize,
                    reinterpret_cast<uint8_t*>(plain.data()), plainLen);
    }
    uint8_t actualTag[kTagSize];
    computeTag(key, header, reinterpret_cast<const uint8_t*>(plain.data()), plainLen, actualTag);
    std::memset(key, 0, sizeof(key));

    uint8_t diff = 0;
    for (size_t i = 0; i < kTagSize; ++i) {
        diff |= (uint8_t)(actualTag[i] ^ expectedTag[i]);
    }
    if (diff != 0) {
        if (!plain.empty()) {
            std::memset(plain.data(), 0, plain.size());
        }
        return false;
    }
    data.swap(plain);
    if (outWasEncrypted) *outWasEncrypted = true;
    if (outIsBytecode) *outIsBytecode = (header[5] & 0x01u) != 0;
    return true;
}

} // namespace crypto
} // namespace autolua
