// SPDX-License-Identifier: GPL-3.0-or-later

// Software Lock Screen passcode store for AppleKeyStore emulation when --allow-passcode
// is enabled (tied to Android's Settings -> Display -> Lock Screen preference).
//
// There is no Secure Enclave here: this guards the iOS Lock Screen and Settings passcode
// flow using a salted PBKDF2-HMAC-SHA256 verifier persisted outside files/root at
// <root_parent>/passcode.state (mode 0600, recoverable by deleting the file). Disk files
// are not encrypted with this passcode.
//
// Header-only with zero external dependencies so kernel/iokit.cpp and tests/host/akstest.cpp
// compile identically.
#pragma once

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "aks.h"

namespace idroid::passcode {

constexpr uint32_t kMagic = 0x43504449u;  // 'IDPC'
constexpr uint32_t kVersion = 1u;
constexpr uint32_t kDefaultIterations = 60000u;
constexpr uint32_t kMaxIterations = 1000000u;
constexpr uint64_t kComingBagHandle = 75u;
constexpr size_t kSaltSize = 16;
constexpr size_t kVerifierSize = 32;
constexpr size_t kStateFileSize = 80;
constexpr size_t kMaxPasscodeLen = 256;
constexpr uint32_t kMaxFailedReported = 9;

// AppleKeyStore / IOKit status codes returned to MobileKeyBag / keybagd.
constexpr int32_t kReturnSuccess = 0;
constexpr int32_t kReturnBadArgument = static_cast<int32_t>(0xe00002c2);
constexpr int32_t kReturnUnsupported = static_cast<int32_t>(0xe00002c7);
constexpr int32_t kReturnWrongPasscode = static_cast<int32_t>(0xe00002ce);  // kIOReturnNotReadable
constexpr int32_t kReturnPasscodeWait = static_cast<int32_t>(0xe00002d8);   // kIOReturnNotReady
constexpr int32_t kReturnIoError = static_cast<int32_t>(0xe00002bc);

// IOKit general-interest message sent on AppleKeyStore lock-state transitions.
constexpr uint32_t kMessageLockStateChanged = 0xe3ffd00du;

// POD passcode state safe to live directly in shm across forked guest processes.
struct State {
  uint8_t enabled = 0;
  uint8_t has_passcode = 0;
  uint8_t locked = 0;
  uint8_t load_failed = 0;
  uint32_t iterations = kDefaultIterations;
  uint32_t failed_attempts = 0;
  uint64_t lockout_until_ns = 0;  // CLOCK_BOOTTIME nanoseconds
  uint8_t salt[kSaltSize]{};
  uint8_t verifier[kVerifierSize]{};
};

// Stack-only HMAC-SHA256 for keys up to 64 bytes (or arbitrary via SHA-256) and short
// messages up to 64 bytes, avoiding per-round heap allocations inside PBKDF2.
inline void hmac_sha256_stack(const uint8_t k0[64], const uint8_t* msg, size_t msg_len,
                              uint8_t out[32]) {
  uint8_t inner[64 + 64];
  for (int i = 0; i < 64; ++i) inner[i] = static_cast<uint8_t>(k0[i] ^ 0x36u);
  if (msg_len) memcpy(inner + 64, msg, msg_len);
  uint8_t ih[32];
  aks::crypto::sha256(inner, 64 + msg_len, ih);
  uint8_t outer[64 + 32];
  for (int i = 0; i < 64; ++i) outer[i] = static_cast<uint8_t>(k0[i] ^ 0x5cu);
  memcpy(outer + 64, ih, 32);
  aks::crypto::sha256(outer, sizeof outer, out);
  aks::crypto::secure_zero(inner, 64 + msg_len);
  aks::crypto::secure_zero(ih, sizeof ih);
  aks::crypto::secure_zero(outer, sizeof outer);
}

// RFC 2898 / RFC 8018 PBKDF2-HMAC-SHA256 producing a 32-byte derived key.
inline bool pbkdf2_sha256_32(const uint8_t* pass, size_t pass_len,
                             const uint8_t* salt, size_t salt_len,
                             uint32_t iterations, uint8_t out[kVerifierSize]) {
  if (!out || iterations == 0 || iterations > kMaxIterations) return false;
  if (pass_len && !pass) return false;
  if (salt_len && !salt) return false;
  uint8_t k0[64]{};
  if (pass_len > 64) {
    aks::crypto::sha256(pass, pass_len, k0);
  } else if (pass_len) {
    memcpy(k0, pass, pass_len);
  }
  uint8_t u[32], t[32];
  // First block: HMAC(pass, salt || BE32(1)).
  if (salt_len + 4 <= 64) {
    uint8_t sb[64];
    if (salt_len) memcpy(sb, salt, salt_len);
    aks::crypto::store_be32(sb + salt_len, 1u);
    hmac_sha256_stack(k0, sb, salt_len + 4, u);
    aks::crypto::secure_zero(sb, salt_len + 4);
  } else {
    std::vector<uint8_t> sb(salt_len + 4);
    if (salt_len) memcpy(sb.data(), salt, salt_len);
    aks::crypto::store_be32(sb.data() + salt_len, 1u);
    aks::crypto::hmac_sha256(k0, 64, sb.data(), sb.size(), u);
    aks::crypto::secure_zero(sb.data(), sb.size());
  }
  memcpy(t, u, 32);
  uint8_t next[32];
  for (uint32_t i = 1; i < iterations; ++i) {
    hmac_sha256_stack(k0, u, 32, next);
    memcpy(u, next, 32);
    for (int j = 0; j < 32; ++j) t[j] ^= u[j];
  }
  memcpy(out, t, 32);
  aks::crypto::secure_zero(k0, sizeof k0);
  aks::crypto::secure_zero(u, sizeof u);
  aks::crypto::secure_zero(t, sizeof t);
  aks::crypto::secure_zero(next, sizeof next);
  return true;
}

inline uint64_t pause_seconds(uint32_t failed) {
  if (failed <= 4) return 0;
  if (failed == 5) return 60;
  if (failed == 6) return 300;
  if (failed == 7 || failed == 8) return 900;
  return 3600;
}

inline std::string state_path_for(const char* root, const char* scratch = nullptr) {
  if (scratch && *scratch) {
    std::string d(scratch);
    while (d.size() > 1 && d.back() == '/') d.pop_back();
    return d + "/passcode.state";
  }
  const std::string home = aks::key_store::parent_dir_of(root);
  if (home.empty() || home == "/") return {};
  return home + "/passcode.state";
}

inline void serialize(const State& st, uint8_t out[kStateFileSize]) {
  memset(out, 0, kStateFileSize);
  aks::crypto::store_le32(out + 0, kMagic);
  aks::crypto::store_le32(out + 4, kVersion);
  aks::crypto::store_le32(out + 8, st.iterations);
  aks::crypto::store_le32(out + 12, st.failed_attempts);
  // [16..23] reserved flags (0)
  memcpy(out + 24, st.salt, kSaltSize);
  memcpy(out + 40, st.verifier, kVerifierSize);
  uint8_t digest[32];
  aks::crypto::sha256(out, 72, digest);
  memcpy(out + 72, digest, 8);
  aks::crypto::secure_zero(digest, sizeof digest);
}

inline bool deserialize(const uint8_t* buf, size_t len, State& out) {
  if (!buf || len != kStateFileSize) return false;
  if (aks::crypto::load_le32(buf + 0) != kMagic) return false;
  if (aks::crypto::load_le32(buf + 4) != kVersion) return false;
  const uint32_t iters = aks::crypto::load_le32(buf + 8);
  if (iters == 0 || iters > kMaxIterations) return false;
  uint8_t digest[32];
  aks::crypto::sha256(buf, 72, digest);
  const bool ok = aks::crypto::ct_memeq(digest, buf + 72, 8);
  aks::crypto::secure_zero(digest, sizeof digest);
  if (!ok) return false;
  out.has_passcode = 1;
  out.iterations = iters;
  out.failed_attempts = aks::crypto::load_le32(buf + 12);
  memcpy(out.salt, buf + 24, kSaltSize);
  memcpy(out.verifier, buf + 40, kVerifierSize);
  return true;
}

inline aks::key_store::LoadResult load_from_file(const std::string& path, State& st) {
  if (path.empty()) return aks::key_store::LoadResult::kIoError;
  int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd < 0) return errno == ENOENT ? aks::key_store::LoadResult::kNotFound : aks::key_store::LoadResult::kIoError;
  uint8_t buf[kStateFileSize + 1];
  size_t total = 0;
  for (;;) {
    const ssize_t n = read(fd, buf + total, sizeof buf - total);
    if (n > 0) {
      total += static_cast<size_t>(n);
      if (total > kStateFileSize) {
        close(fd);
        aks::crypto::secure_zero(buf, sizeof buf);
        return aks::key_store::LoadResult::kMalformed;
      }
      continue;
    }
    if (n == 0) break;
    if (errno == EINTR) continue;
    const int err = errno;
    close(fd);
    aks::crypto::secure_zero(buf, sizeof buf);
    errno = err;
    return aks::key_store::LoadResult::kIoError;
  }
  close(fd);
  const bool ok = deserialize(buf, total, st);
  aks::crypto::secure_zero(buf, sizeof buf);
  return ok ? aks::key_store::LoadResult::kOk : aks::key_store::LoadResult::kMalformed;
}

inline bool save_to_file(const std::string& path, const State& st,
                         aks::key_store::DirSyncFn sync_dir = aks::key_store::fsync_dir) {
  if (path.empty()) return false;
  const std::string dir = aks::key_store::parent_dir_of(path.c_str());
  if (dir.empty()) return false;
  if (!st.has_passcode) {
    if (unlink(path.c_str()) != 0 && errno != ENOENT) return false;
    return sync_dir(dir);
  }
  uint8_t buf[kStateFileSize];
  serialize(st, buf);
  std::string tmpl = path + ".tmp.XXXXXX";
  std::vector<char> tmp(tmpl.begin(), tmpl.end());
  tmp.push_back('\0');
  int fd = mkstemp(tmp.data());
  if (fd < 0) {
    aks::crypto::secure_zero(buf, sizeof buf);
    return false;
  }
  (void)fchmod(fd, 0600);
  size_t off = 0;
  while (off < sizeof buf) {
    const ssize_t w = write(fd, buf + off, sizeof buf - off);
    if (w < 0) {
      if (errno == EINTR) continue;
      const int err = errno;
      close(fd);
      unlink(tmp.data());
      aks::crypto::secure_zero(buf, sizeof buf);
      errno = err;
      return false;
    }
    off += static_cast<size_t>(w);
  }
  aks::crypto::secure_zero(buf, sizeof buf);
  const bool synced = (fsync(fd) == 0);
  const int sync_err = synced ? 0 : errno;
  const bool closed = (close(fd) == 0);
  const int close_err = closed ? 0 : errno;
  if (!synced || !closed) {
    unlink(tmp.data());
    errno = !synced ? sync_err : close_err;
    return false;
  }
  if (rename(tmp.data(), path.c_str()) != 0) {
    const int err = errno;
    unlink(tmp.data());
    errno = err;
    return false;
  }
  return sync_dir(dir);
}

inline void clear_secret(State& st) {
  st.has_passcode = 0;
  st.locked = 0;
  st.failed_attempts = 0;
  st.lockout_until_ns = 0;
  st.iterations = kDefaultIterations;
  aks::crypto::secure_zero(st.salt, sizeof st.salt);
  aks::crypto::secure_zero(st.verifier, sizeof st.verifier);
}

inline bool make_verifier(const uint8_t* code, size_t code_len,
                          uint8_t out_salt[kSaltSize], uint8_t out_verifier[kVerifierSize],
                          uint32_t iterations = kDefaultIterations,
                          aks::RandomFn rng = aks::default_random) {
  if (!code || code_len == 0 || code_len > kMaxPasscodeLen) return false;
  if (!rng(out_salt, kSaltSize)) return false;
  return pbkdf2_sha256_32(code, code_len, out_salt, kSaltSize, iterations, out_verifier);
}

inline bool check_verifier(const uint8_t* code, size_t code_len,
                           const uint8_t salt[kSaltSize], const uint8_t verifier[kVerifierSize],
                           uint32_t iterations) {
  if (!code || code_len == 0 || code_len > kMaxPasscodeLen) return false;
  uint8_t got[kVerifierSize];
  if (!pbkdf2_sha256_32(code, code_len, salt, kSaltSize, iterations, got)) return false;
  const bool ok = aks::crypto::ct_memeq(got, verifier, kVerifierSize);
  aks::crypto::secure_zero(got, sizeof got);
  return ok;
}

// aks_get_lock_state bits: 1 = locked, 2 = no passcode set, 4 = unlocked since boot.
// Software-only mode keeps bit 4 set so launchd services waiting on First Unlock do not stall.
inline uint64_t get_lock_state_bits(const State& st) {
  if (!st.enabled || (!st.has_passcode && !st.load_failed)) return 2u | 4u;
  if (st.load_failed) return 1u | 4u;
  return (st.locked ? 1u : 0u) | 4u;
}

// Minimal canonical DER helper for aks_get_device_state / extended_device_state (sel 17 / 35).
inline std::vector<uint8_t> der_kv(const char* key, uint64_t val) {
  const size_t klen = strlen(key);
  uint8_t be[8];
  aks::crypto::store_be64(be, val);
  size_t from = 7;
  for (size_t i = 0; i < 7; ++i) {
    if (be[i] != 0 || (be[i + 1] & 0x80u) != 0) {
      from = i;
      break;
    }
  }
  const size_t vlen = 8 - from;
  const size_t body = 2 + klen + 2 + vlen;
  std::vector<uint8_t> out;
  out.reserve(2 + body);
  out.push_back(0x30);
  out.push_back(static_cast<uint8_t>(body));
  out.push_back(0x0c);
  out.push_back(static_cast<uint8_t>(klen));
  out.insert(out.end(), key, key + klen);
  out.push_back(0x02);
  out.push_back(static_cast<uint8_t>(vlen));
  out.insert(out.end(), be + from, be + 8);
  return out;
}

inline void encode_device_state_der(const State& st, uint64_t now_ns, std::vector<uint8_t>& out) {
  out.clear();
  if (!st.enabled || (!st.has_passcode && !st.load_failed)) {
    static constexpr uint8_t kDisabled[] = {0x31, 10, 0x30, 8, 0x0c, 3, 's', 'l', 's', 0x02, 1, 3};
    out.assign(kDisabled, kDisabled + sizeof kDisabled);
    return;
  }
  const uint64_t locked = (st.load_failed || st.locked) ? 1u : 0u;
  const uint64_t wait_secs = (st.lockout_until_ns > now_ns)
                                 ? (st.lockout_until_ns - now_ns + 999999999ull) / 1000000000ull
                                 : 0u;
  const uint64_t failed_cap = std::min<uint32_t>(st.failed_attempts, kMaxFailedReported);
  // Canonical DER SET OF sorts the encoded TLV elements byte-wise (so shorter lengths precede longer ones).
  std::vector<std::vector<uint8_t>> items = {
      der_kv("sb", wait_secs),
      der_kv("sfa", failed_cap),
      der_kv("sls", locked),
      der_kv("ss", locked | 4u),
  };
  std::sort(items.begin(), items.end());
  size_t total = 0;
  for (const auto& it : items) total += it.size();
  out.reserve(2 + total);
  out.push_back(0x31);
  out.push_back(static_cast<uint8_t>(total));
  for (const auto& it : items) out.insert(out.end(), it.begin(), it.end());
}

// Extracts the first element from MobileKeyBag's packed data blob:
//   [u32 count][u32 item0_len][item0_bytes...]
inline void first_packed_item(const uint8_t* buf, size_t len, const uint8_t** out_ptr, size_t* out_len) {
  *out_ptr = nullptr;
  *out_len = 0;
  if (!buf || len < 8) return;
  const uint32_t count = aks::crypto::load_le32(buf);
  const uint32_t item_len = aks::crypto::load_le32(buf + 4);
  if (count == 0 || item_len > len - 8) return;
  *out_ptr = buf + 8;
  *out_len = item_len;
}

}  // namespace idroid::passcode
