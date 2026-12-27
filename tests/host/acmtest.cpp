// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the Apple Credential Manager stand-in: SEPControl and verify policy.
//   scripts/test-host.sh
#include <cstdio>
#include <cstring>
#include <vector>

#include "../../kernel/acm.h"

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

namespace {

void add(std::vector<uint8_t>& v, uint32_t word) {
  uint8_t b[4];
  memcpy(b, &word, 4);
  v.insert(v.end(), b, b + 4);
}

// A SEPControl request as the client library lays it out: header, context, one parameter
// per entry of `parameters` (its length), then the input.
std::vector<uint8_t> request(const std::vector<uint32_t>& input,
                             const std::vector<uint32_t>& parameters = {}) {
  std::vector<uint8_t> v = {'D', 'R', 'C', 'S', 0x33, 0, 0, 2};
  v.resize(8 + 16);
  add(v, static_cast<uint32_t>(parameters.size()));
  for (uint32_t bytes : parameters) {
    add(v, 1);
    add(v, bytes);
    v.resize(v.size() + bytes);
  }
  add(v, static_cast<uint32_t>(4 * input.size()));
  for (uint32_t word : input) add(v, word);
  return v;
}

// The answer's length, or -1 for a request refused.
long answer(const std::vector<uint8_t>& v, size_t size) {
  uint32_t length = 0xffffffff;
  return idroid::acm::sep_control(v.data(), size, length) ? static_cast<long>(length) : -1;
}
long answer(const std::vector<uint8_t>& v) { return answer(v, v.size()); }

// A verify-policy request: header, context, the policy's name, then its flags.
std::vector<uint8_t> verify(const char* policy) {
  std::vector<uint8_t> v = {'D', 'R', 'C', 'S', 0x03, 0, 0, 2};
  v.resize(8 + 16);
  v.insert(v.end(), policy, policy + strlen(policy) + 1);
  v.push_back(1);
  v.resize(v.size() + 8);
  return v;
}

bool owner(const std::vector<uint8_t>& v, size_t size) {
  return idroid::acm::device_owner_policy(v.data(), size);
}
bool owner(const std::vector<uint8_t>& v) { return owner(v, v.size()); }

std::vector<uint8_t> env_var(uint32_t id) {
  std::vector<uint8_t> v = {'D', 'R', 'C', 'S', 0x19, 0, 0, 2};
  add(v, id);
  return v;
}

std::vector<uint8_t> acl_request(uint8_t cmd, const std::vector<uint8_t>& constraint,
                                 const std::vector<uint8_t>* operation = nullptr,
                                 const std::vector<uint32_t>& param_lens = {}) {
  std::vector<uint8_t> v = {'D', 'R', 'C', 'S', cmd, 0, 0, 2};
  v.resize(8 + 16, 0xaa);
  add(v, static_cast<uint32_t>(constraint.size()));
  v.insert(v.end(), constraint.begin(), constraint.end());
  if (operation) {
    add(v, static_cast<uint32_t>(operation->size()));
    v.insert(v.end(), operation->begin(), operation->end());
  }
  v.push_back(1);  // preflight
  add(v, 0);       // max_global_cred_age
  add(v, static_cast<uint32_t>(param_lens.size()));
  for (uint32_t len : param_lens) {
    add(v, 7);
    add(v, len);
    v.resize(v.size() + len, 0x11);
  }
  return v;
}

}  // namespace

int main() {
  const auto v16 = env_var(16), v20 = env_var(20), v69 = env_var(69);
  check(v16.size() == 12, "GetEnvironmentVariable request is 12 bytes");
  check(idroid::acm::absent_env_variable(v16.data(), v16.size()), "preboot variable 16 is absent");
  check(idroid::acm::absent_env_variable(v20.data(), v20.size()), "preboot variable 20 is absent");
  check(!idroid::acm::absent_env_variable(v69.data(), v69.size()), "pool info variable 69 keeps zero reply");
  check(!idroid::acm::absent_env_variable(v16.data(), 8), "truncated env variable request is not absent");

  const auto policy = verify("DeviceOwnerAuthentication");
  check(policy.size() == 59, "the device owner's request is the 59 bytes seen");
  check(owner(policy), "DeviceOwnerAuthentication is answered");
  check(owner(verify("DeviceOwnerAuthenticationWithBiometrics")), "and with biometrics");
  check(idroid::acm::biometrics_only_policy(
            verify("DeviceOwnerAuthenticationWithBiometrics").data(),
            verify("DeviceOwnerAuthenticationWithBiometrics").size()),
        "biometrics-only exact match");
  check(!idroid::acm::biometrics_only_policy(policy.data(), policy.size()),
        "plain DeviceOwnerAuthentication is not biometrics-only");
  check(!idroid::acm::biometrics_only_policy(
            verify("DeviceOwnerAuthenticationWithBiometricsOrWatch").data(),
            verify("DeviceOwnerAuthenticationWithBiometricsOrWatch").size()),
        "WithBiometricsOrWatch is not biometrics-only");
  {
    uint8_t bio[idroid::acm::kUnsatisfiedBiometrySize];
    idroid::acm::encode_unsatisfied_biometry(bio);
    uint32_t hdr[5];
    memcpy(hdr, bio, sizeof hdr);
    check(sizeof bio == 241 && hdr[0] == 0 && hdr[1] == 3 && hdr[2] == 1 && hdr[3] == 1 &&
              hdr[4] == 221,
          "unsatisfied biometry requirement has 221B payload");
  }
  check(!owner(verify("DeviceRegistration")), "another policy is not");
  check(!owner(policy, 24) && !owner(policy, 49), "a name cut short is refused");
  const auto* reply = idroid::acm::kUnsatisfiedPasscode;
  check(sizeof idroid::acm::kUnsatisfiedPasscode == 24, "verdict, header and data: 24 bytes");
  check(reply[0] == 0, "the policy is not satisfied");
  check(reply[1] == 1 && reply[4] == 4, "a passcode requirement with 4 bytes of data");

  const auto status = request({1, 2, 0});
  check(status.size() == 44, "the ratchet's status request is the 44 bytes seen");
  check(answer(status) == 0x200, "the ratchet's configuration and status: 512 bytes");
  check(answer(request({1, 2, 0}, {0, 5})) == 0x200, "parameters before the input are skipped");
  check(answer(request({1, 1, 0})) == 0, "the ratchet's reset: an empty answer");
  check(answer(request({2, 2, 0})) == 0, "another control code: an empty answer");
  check(answer(request({})) == 0, "no input: an empty answer");
  bool refused = true;
  for (size_t size = 0; size < status.size(); ++size) refused = refused && answer(status, size) == -1;
  check(refused, "a request cut short is refused");
  auto bad = request({1, 2, 0}, {4});
  memset(bad.data() + 32, 0xff, 4);  // the parameter's length
  check(answer(bad) == -1, "a parameter longer than the request is refused");

  // External-form lookup (0x12 / 0x25)
  using namespace idroid::acm;
  std::vector<uint8_t> ext = {'D', 'R', 'C', 'S', 0x12, 0, 0, 2};
  ext.resize(24, 0);
  bool non_zero = true;
  check(!external_form_request(nullptr, 24, non_zero), "null external form rejected");
  check(external_form_request(ext.data(), ext.size(), non_zero) && !non_zero,
        "all-zero external form reported as zero");
  ext[15] = 0x42;
  check(external_form_request(ext.data(), ext.size(), non_zero) && non_zero,
        "non-zero 16-byte external form accepted");
  check(!external_form_request(ext.data(), 23, non_zero) &&
            !external_form_request(ext.data(), 25, non_zero),
        "wrong-length external form rejected");

  // VerifyAclConstraint (0x0b) and VerifyAclConstraintForOperation (0x20)
  const std::vector<uint8_t> der_true = {0x01, 0x01, 0xff};
  const std::vector<uint8_t> der_true_01 = {0x01, 0x01, 0x01};
  const std::vector<uint8_t> der_false = {0x01, 0x01, 0x00};
  // {"cup": true}, {"cbio": {}}, {"cuse": true}
  const std::vector<uint8_t> der_passcode = {0x31, 0x0a, 0x30, 0x08, 0x0c, 0x03,
                                             'c',  'u',  'p',  0x01, 0x01, 0xff};
  const std::vector<uint8_t> der_bio = {0x31, 0x0a, 0x30, 0x08, 0x0c, 0x04,
                                        'c',  'b',  'i',  'o',  0x31, 0x00};
  const std::vector<uint8_t> der_presence = {0x31, 0x0b, 0x30, 0x09, 0x0c, 0x04,
                                             'c',  'u',  's',  'e',  0x01, 0x01, 0xff};
  const std::vector<uint8_t> op_encrypt = {'o', 'e'};
  const std::vector<uint8_t> op_empty = {};

  auto r_true_b = acl_request(0x0b, der_true);
  auto r_true_20 = acl_request(0x20, der_true, &op_encrypt, {4, 0});
  auto r_true_01 = acl_request(0x20, der_true_01, &op_encrypt);
  auto r_true_empty_op = acl_request(0x20, der_true, &op_empty);
  check(verify_acl_constraint(r_true_b.data(), r_true_b.size(), false) == AclVerdict::kSatisfied,
        "0x0b DER true constraint is satisfied");
  check(verify_acl_constraint(r_true_20.data(), r_true_20.size(), true) == AclVerdict::kSatisfied,
        "0x20 DER true constraint with op and params is satisfied");
  check(verify_acl_constraint(r_true_01.data(), r_true_01.size(), true) == AclVerdict::kSatisfied,
        "0x20 Security der_encode_boolean true (0x01) is satisfied");
  check(verify_acl_constraint(r_true_empty_op.data(), r_true_empty_op.size(), true) ==
            AclVerdict::kSatisfied,
        "0x20 DER true constraint with empty op is satisfied");

  auto r_false = acl_request(0x20, der_false, &op_encrypt);
  check(verify_acl_constraint(r_false.data(), r_false.size(), true) ==
            AclVerdict::kUnsatisfiedDenied,
        "DER false constraint is denied");

  auto r_cup = acl_request(0x20, der_passcode, &op_encrypt);
  auto r_bio = acl_request(0x0b, der_bio);
  auto r_cuse = acl_request(0x20, der_presence, &op_encrypt);
  check(verify_acl_constraint(r_cup.data(), r_cup.size(), true) ==
            AclVerdict::kUnsatisfiedPasscode,
        "passcode dict constraint returns unsatisfied passcode");
  check(verify_acl_constraint(r_bio.data(), r_bio.size(), false) ==
            AclVerdict::kUnsatisfiedPasscode,
        "biometry dict constraint returns unsatisfied passcode");
  check(verify_acl_constraint(r_cuse.data(), r_cuse.size(), true) ==
            AclVerdict::kUnsatisfiedPasscode,
        "user presence dict constraint returns unsatisfied passcode");

  std::vector<uint8_t> der_long_set = {0x31, 0x81, 0x80};
  der_long_set.resize(3 + 0x80, 0);
  auto r_long_set = acl_request(0x0b, der_long_set);
  check(verify_acl_constraint(r_long_set.data(), r_long_set.size(), false) ==
            AclVerdict::kUnsatisfiedPasscode,
        "long-form DER SET constraint returns unsatisfied passcode");

  bool all_trunc_bad = true;
  for (size_t sz = 0; sz < r_true_20.size(); ++sz)
    all_trunc_bad =
        all_trunc_bad && verify_acl_constraint(r_true_20.data(), sz, true) == AclVerdict::kInvalid;
  check(all_trunc_bad, "every truncated 0x20 request is rejected");

  check(verify_acl_constraint(nullptr, 64, false) == AclVerdict::kInvalid,
        "null ACL request rejected");

  auto r_trail = r_true_b;
  r_trail.push_back(0);
  check(verify_acl_constraint(r_trail.data(), r_trail.size(), false) == AclVerdict::kInvalid,
        "trailing bytes on 0x0b request rejected");

  auto r_bad_bool = acl_request(0x0b, {0x01, 0x01, 0x02});
  check(verify_acl_constraint(r_bad_bool.data(), r_bad_bool.size(), false) == AclVerdict::kInvalid,
        "invalid DER boolean byte rejected");

  auto r_bad_der = acl_request(0x0b, {0x31, 0x81, 0x02, 0x00, 0x00});
  check(verify_acl_constraint(r_bad_der.data(), r_bad_der.size(), false) == AclVerdict::kInvalid,
        "non-minimal DER length in constraint rejected");

  auto r_indef_der = acl_request(0x0b, {0x31, 0x80, 0x00, 0x00});
  check(verify_acl_constraint(r_indef_der.data(), r_indef_der.size(), false) == AclVerdict::kInvalid,
        "indefinite DER length in constraint rejected");

  auto r_overflow_param = acl_request(0x0b, der_true, nullptr, {4});
  memset(r_overflow_param.data() + r_overflow_param.size() - 8, 0xff, 4);
  check(verify_acl_constraint(r_overflow_param.data(), r_overflow_param.size(), false) ==
            AclVerdict::kInvalid,
        "overflowing parameter length rejected");

  check(sizeof kSatisfiedEmpty == 20 && kSatisfiedEmpty[0] == 1 && kSatisfiedEmpty[1] == 6 &&
            kSatisfiedEmpty[2] == 2 && kSatisfiedEmpty[4] == 0,
        "kSatisfiedEmpty carries 20-byte satisfied leaf requirement");
  check(sizeof kUnsatisfiedEmpty == 20 && kUnsatisfiedEmpty[0] == 0 && kUnsatisfiedEmpty[1] == 6 &&
            kUnsatisfiedEmpty[2] == 1 && kUnsatisfiedEmpty[4] == 0,
        "kUnsatisfiedEmpty carries 20-byte unsatisfied leaf requirement");

  if (failures) {
    fprintf(stderr, "acmtest: %d failed\n", failures);
    return 1;
  }
  printf("acmtest: all ok\n");
}
