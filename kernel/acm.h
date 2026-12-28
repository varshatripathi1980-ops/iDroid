// SPDX-License-Identifier: GPL-3.0-or-later

// What the Apple Credential Manager stand-in answers to the commands that take reading a
// request, apart from the rest of the IOKit emulation so that it can be tested alone
// (tests/host/acmtest.cpp).
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace idroid::acm {

// Header (4-byte 'DRCS' magic, command byte, 2 reserved bytes, version byte) + 16-byte context id.
constexpr size_t kHeaderSize = 8;
constexpr size_t kContextIdSize = 16;
constexpr size_t kPrefixSize = kHeaderSize + kContextIdSize;

// The size of the answer to the ratchet's "configuration and status": LocalAuthentication
// takes exactly this many bytes, and reads the status from offset 0x100 of them.
constexpr uint32_t kRatchetStateSize = 0x200;

// The answer to "verify policy" (command 0x03) for a device owner's policy on a device
// with no passcode: not satisfied (the word the library reads as the verdict), then the one
// requirement that would satisfy it, a validated passcode, as the library deserializes it:
// type 1, state 1 (not met), 1 (the two words its own new requirements start with), then 4
// bytes of data, 0. coreauthd (ModuleACM) turns that requirement into its passcode
// mechanism, which finds no passcode set and answers LAErrorPasscodeNotSet (-5): what
// Photos takes to mean there is nothing to ask for. Nothing is ever answered as satisfied.
constexpr uint32_t kUnsatisfiedPasscode[] = {0, 1, 1, 1, 4, 0};

// Satisfied counterpart to kUnsatisfiedPasscode: verdict 1 (satisfied), validated passcode
// requirement (type 1, state 2 = satisfied, priority 1, 4 bytes of data = 0).
constexpr uint32_t kSatisfiedPasscode[] = {1, 1, 2, 1, 4, 0};

// Satisfied reply for verify-ACL-constraint (0x0b / 0x20) when the evaluated constraint is
// DER BOOLEAN true (an empty-flag SecAccessControl with no passcode or biometric
// requirement): verdict 1 (satisfied), followed by a 0-byte leaf requirement
// (type 6, state 2 = satisfied, priority 1, data length 0). ACMLib's requirement allocator
// requires 1..10 children on AND/OR types (4/5), so a 0-child AND returns -3 (LAErrorParameter).
constexpr uint32_t kSatisfiedEmpty[] = {1, 6, 2, 1, 0};

// Unsatisfied reply with no satisfiable UI mechanism (used for DER BOOLEAN false constraints):
// verdict 0 (not satisfied), 0-byte leaf requirement with state 1 (not met).
constexpr uint32_t kUnsatisfiedEmpty[] = {0, 6, 1, 1, 0};

// Unsatisfied biometry requirement: verdict 0 (not satisfied), type 3 (BiometryMatched:
// Touch ID / Pearl), state 1 (not met), priority 1, 221-byte zero payload (ACMLib's
// Util_AllocRequirement requires exactly 221 bytes for type 3). CoreAuth routes this to
// MechanismPearl / biometrickitd, which reports no Face ID enrolled / unavailable instead
// of claiming Face ID is set up.
constexpr size_t kBiometryPayloadSize = 221;
constexpr size_t kUnsatisfiedBiometrySize = 20 + kBiometryPayloadSize;

inline void encode_unsatisfied_biometry(uint8_t out[kUnsatisfiedBiometrySize]) {
  memset(out, 0, kUnsatisfiedBiometrySize);
  const uint32_t hdr[5] = {0, 3, 1, 1, static_cast<uint32_t>(kBiometryPayloadSize)};
  memcpy(out, hdr, sizeof hdr);
}

// Validates an external-form lookup request (commands 0x12 and 0x25): 8-byte header followed
// by the 16-byte externalized context identifier. Sets `non_zero` when any id byte is non-zero.
inline bool external_form_request(const void* request, size_t size, bool& non_zero) {
  if (!request || size != kPrefixSize) return false;
  const auto* id = static_cast<const uint8_t*>(request) + kHeaderSize;
  uint8_t acc = 0;
  for (size_t i = 0; i < kContextIdSize; ++i) acc |= id[i];
  non_zero = acc != 0;
  return true;
}

enum class AclVerdict {
  kInvalid,
  kSatisfied,
  kUnsatisfiedPasscode,
  kUnsatisfiedDenied,
};

// Minimal check that [data, data + len) is a single complete DER TLV with expected tag.
inline bool exact_der_tlv(const uint8_t* data, size_t len, uint8_t expected_tag) {
  if (!data || len < 2 || data[0] != expected_tag) return false;
  size_t off = 2;
  size_t body = data[1];
  if (body & 0x80) {
    const size_t n = body & 0x7f;
    if (n == 0 || n > 4 || len < 2 + n) return false;
    if (data[2] == 0) return false;  // non-minimal length encoding
    body = 0;
    for (size_t i = 0; i < n; ++i) body = (body << 8) | data[2 + i];
    if (body < 0x80) return false;  // should have used short form
    off = 2 + n;
  }
  return len - off == body;
}

// Verify-ACL-constraint request layout (commands 0x0b and 0x20):
//   header (8) | context (16) | constraint_len (u32) | constraint[constraint_len]
//   [| op_len (u32) | op[op_len]]   (only for command 0x20, VerifyAclConstraintForOperation)
//   | preflight (u8) | max_global_cred_age (u32)
//   | param_count (u32) | param_count * (type u32, len u32, data[len])
//
// Only an explicit DER BOOLEAN true ({0x01, 0x01, 0xff}, or {0x01, 0x01, 0x01} from
// Security's der_encode_boolean) is answered as satisfied. Any structured DER dictionary
// constraint (passcode, biometry, user presence, companion, k-of-n) returns
// kUnsatisfiedPasscode; DER BOOLEAN false returns kUnsatisfiedDenied.
inline AclVerdict verify_acl_constraint(const void* request, size_t size, bool has_operation) {
  if (!request || size < kPrefixSize) return AclVerdict::kInvalid;
  const auto* in = static_cast<const uint8_t*>(request);
  size_t at = kPrefixSize;
  auto word = [&](uint32_t& v) {
    if (size - at < 4) return false;
    memcpy(&v, in + at, 4);
    at += 4;
    return true;
  };

  uint32_t constraint_len = 0;
  if (!word(constraint_len) || constraint_len == 0 || constraint_len > size - at)
    return AclVerdict::kInvalid;
  const uint8_t* constraint = in + at;
  at += constraint_len;

  if (has_operation) {
    uint32_t op_len = 0;
    if (!word(op_len) || op_len > size - at) return AclVerdict::kInvalid;
    at += op_len;
  }

  // preflight (1 byte) + max_global_cred_age (4 bytes)
  if (size - at < 5) return AclVerdict::kInvalid;
  at += 5;

  uint32_t params = 0;
  if (!word(params)) return AclVerdict::kInvalid;
  for (uint32_t i = 0; i < params; ++i) {
    uint32_t type = 0, bytes = 0;
    if (!word(type) || !word(bytes) || bytes > size - at) return AclVerdict::kInvalid;
    at += bytes;
  }
  if (at != size) return AclVerdict::kInvalid;

  if (constraint_len == 3 && constraint[0] == 0x01 && constraint[1] == 0x01) {
    if (constraint[2] == 0xff || constraint[2] == 0x01) return AclVerdict::kSatisfied;
    if (constraint[2] == 0x00) return AclVerdict::kUnsatisfiedDenied;
    return AclVerdict::kInvalid;
  }
  if (exact_der_tlv(constraint, constraint_len, 0x31)) return AclVerdict::kUnsatisfiedPasscode;
  return AclVerdict::kInvalid;
}

// The request: the command header (8 bytes), the context (16), the policy's name and its
// NUL, then flags and parameters. True where the request holds a name and it is one of the
// device owner's policies (DeviceOwnerAuthentication, ...WithBiometrics, ...WithWatch);
// other policies are not answered here.
inline bool device_owner_policy(const void* request, size_t size) {
  constexpr size_t kName = 8 + 16;
  constexpr char kPrefix[] = "DeviceOwnerAuthentication";
  if (size <= kName) return false;
  const auto* name = static_cast<const char*>(request) + kName;
  return memchr(name, 0, size - kName) && !strncmp(name, kPrefix, sizeof kPrefix - 1);
}

// Exact biometrics-only device-owner policy (no passcode fallback). iDroid has no Face ID /
// Touch ID sensor or enrollment; returning kUnsatisfiedPasscode while a passcode is set makes
// coreauthd report biometrics as available/enrolled, blocking Turn Passcode Off with
// "Face ID Is Set Up".
inline bool biometrics_only_policy(const void* request, size_t size) {
  constexpr size_t kName = 8 + 16;
  constexpr char kNameStr[] = "DeviceOwnerAuthenticationWithBiometrics";
  if (size <= kName + sizeof kNameStr - 1) return false;
  const auto* name = static_cast<const char*>(request) + kName;
  return memchr(name, 0, size - kName) && !strcmp(name, kNameStr);
}

// Stolen Device Protection ratchet check sent by iOS Settings -> Face ID & Passcode.
// On a device with no passcode set, returning kUnsatisfiedPasscode lets coreauthd report
// LAErrorPasscodeNotSet rather than failing with kIOReturnUnsupported.
inline bool ratchet_policy(const void* request, size_t size) {
  constexpr size_t kName = 8 + 16;
  constexpr char kNameStr[] = "BiometricRatchetAuthentication";
  if (size <= kName + sizeof kNameStr - 1) return false;
  const auto* name = static_cast<const char*>(request) + kName;
  return memchr(name, 0, size - kName) && !strcmp(name, kNameStr);
}

// GetEnvironmentVariable (command 0x19): header (8 bytes) followed by the variable's u32
// id. On macOS, SecurityAgent queries variables 16 and 20 at login for preboot/SmartCard
// token credentials; answering them with 4 zero bytes makes SecurityAgent treat "" as a
// paired SmartCard user and poll ctkd for 120 seconds before showing the login window.
// Answering them as absent (kIOReturnNotFound) lets login proceed immediately, while other
// variables keep their 4-byte zero reply.
inline bool absent_env_variable(const void* request, size_t size) {
  if (size < 8 + 4) return false;
  uint32_t id = 0;
  memcpy(&id, static_cast<const uint8_t*>(request) + 8, 4);
  return id == 16 || id == 20;
}

// GetEnvironmentVariable id 69 (ACMPoolInfo): 26-byte little-endian summary read by coreauthd
// after context creation to track disposable and total context pool capacity:
//   [0..1]   max total contexts
//   [2..3]   max disposable contexts
//   [4..5]   active total contexts
//   [6..7]   active disposable contexts
//   [8..9]   active persistent contexts (0)
//   [10..25] age bucket counts (0)
constexpr uint32_t kEnvVarPoolInfo = 69;
constexpr size_t kPoolInfoSize = 26;

inline void encode_pool_info(uint16_t max_total, uint16_t active, uint8_t out[kPoolInfoSize]) {
  memset(out, 0, kPoolInfoSize);
  const uint16_t max_disp = static_cast<uint16_t>((uint32_t{max_total} * 3u) / 4u);
  const uint16_t clamped = active <= max_total ? active : max_total;
  const uint16_t disp = active <= max_disp ? active : max_disp;
  auto put16 = [&](size_t off, uint16_t v) {
    out[off] = static_cast<uint8_t>(v & 0xffu);
    out[off + 1] = static_cast<uint8_t>(v >> 8);
  };
  put16(0, max_total);
  put16(2, max_disp);
  put16(4, clamped);
  put16(6, disp);
}

// SEPControl's request: the command header (8 bytes: 'DRCS', 0x33, version), the context
// (16), a parameter count (u32) and that many parameters (type u32, length u32, data), then
// the input's length (u32) and the input. Sets `length` to the number of bytes the answer
// carries after its own length word; false where the request does not hold together.
//
// The one input known here is {1, 2, 0} (three u32): the Stolen Device Protection ratchet's
// configuration and status. All zero is a ratchet that was never started, which is that of
// a device with no passcode. Everything else (such as {1, 1, 0}, the ratchet's reset) is
// answered empty.
inline bool sep_control(const void* request, size_t size, uint32_t& length) {
  const auto* in = static_cast<const uint8_t*>(request);
  size_t at = 8 + 16;
  auto word = [&](uint32_t& v) {
    if (size < 4 || at > size - 4) return false;
    memcpy(&v, in + at, 4);
    at += 4;
    return true;
  };
  uint32_t parameters = 0, input = 0;
  if (!word(parameters)) return false;
  for (uint32_t i = 0; i < parameters; ++i) {
    uint32_t type = 0, bytes = 0;
    if (!word(type) || !word(bytes) || bytes > size - at) return false;
    at += bytes;
  }
  if (!word(input) || input > size - at) return false;
  length = 0;
  if (input == 12) {
    uint32_t code = 0, operation = 0;
    if (!word(code) || !word(operation)) return false;
    if (code == 1 && operation == 2) length = kRatchetStateSize;
  }
  return true;
}

}  // namespace idroid::acm
