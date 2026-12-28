// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the Apple Credential Manager stand-in: SEPControl, verify policy, and a Mac's
// password check.
//   scripts/test-host.sh
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "../../kernel/acm.h"
#include "../../kernel/acm_password.h"
#include "admin_record.h"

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

// ---- A Mac's password check (kernel/acm_password.h) ----

const uint8_t* text(const char* s) { return reinterpret_cast<const uint8_t*>(s); }

void password_primitives() {
  using namespace idroid::aks::crypto;
  std::vector<uint8_t> out(64);
  sha512(text("abc"), 3, out.data());
  check(out == unhex("ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
                     "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f"), "SHA-512 of abc");
  const std::vector<uint8_t> a(200, 'a');
  sha512(a.data(), a.size(), out.data());
  check(out == unhex("4b11459c33f52a22ee8236782714c150a3b2c60994e9acee17fe68947a3e6789"
                     "f31e7668394592da7bef827cddca88c4e6f86e4df7ed1ae6cba71f3e98faee9f"),
        "SHA-512 over two blocks");
  out.resize(100);
  pbkdf2_sha512(text("password"), 8, text("salt"), 4, 3, out.data(), out.size());
  check(out == unhex("b6b07cb2cebf4ad84468391a543824fccffe0e0769dbe6bddf10a65673c4b648"
                     "e612d44918f9ce9a19a1294cf5140628084ba994c3b21a4ef4741220b811c633"
                     "cfc0641fccbcc4164f1bbfcb1f33f595ae9aa4a33ddcce570157775980362c0e"
                     "e28aa340"), "PBKDF2-HMAC-SHA512 over two blocks");
  // AES-256-GCM, test case 14 of the GCM specification: a zero key, IV and block.
  const std::vector<uint8_t> zero(32);
  uint8_t sealed[16], tag[16], opened[16];
  aes256_gcm(zero.data(), zero.data(), 12, zero.data(), 16, false, sealed, tag);
  check(std::vector<uint8_t>(sealed, sealed + 16) == unhex("cea7403d4d606b6e074ec5d3baf39d18") &&
            std::vector<uint8_t>(tag, tag + 16) == unhex("d0d1c8a799996bf0265b98b5d48ab919"),
        "AES-256-GCM seals");
  check(aes256_gcm_open(zero.data(), zero.data(), 12, sealed, 16, tag, opened) &&
            !memcmp(opened, zero.data(), 16), "AES-256-GCM opens");
  tag[0] ^= 1;
  check(!aes256_gcm_open(zero.data(), zero.data(), 12, sealed, 16, tag, opened), "AES-256-GCM refuses a wrong tag");
}

void password_records() {
  using namespace idroid::acm;
  // A password a Mac's sheet sealed, "darwin", with the seed and context of tiann/iDroid#3998.
  const auto seed = unhex("4a0f06a22d9a2a3849ab7a6aefa3f346c974f764ac5d33c2aa2ae30c911a295b");
  auto context = unhex("35d692dc4d460e98848f9ee9a2209b5b");
  const auto sealed = unhex("021f5c11d0ed259c9c4748caebfb9490c853c7a74d0470abd1c2ff5b00bd3184f710dd5543e675");
  std::string password;
  check(open_password(seed.data(), context.data(), sealed.data(), sealed.size(), password) &&
            password == "darwin", "a password sealed by a Mac opens");
  check(!open_password(seed.data(), context.data(), sealed.data(), 32, password), "a short one is refused");
  context[0] ^= 1;
  check(!open_password(seed.data(), context.data(), sealed.data(), sealed.size(), password) &&
            password.empty(), "one sealed for another context is refused");

  const auto record = unhex(kRecord);
  check(record_matches(record, "correct horse"), "a record matches its password");
  check(!record_matches(record, "correct horsf") && !record_matches(record, ""), "and no other");
  check(group_users(unhex(kGroup)) == std::vector<std::string>{"root", "user"}, "a group's users");
  // A list cut short or with any byte changed is read within its bounds (run with ASan).
  size_t matched = 0;
  for (size_t n = 0; n < record.size(); ++n) matched += record_matches({record.begin(), record.begin() + n}, "x");
  // Not the iteration count's bytes (an integer, 0x11, of 1000): they only make it slow.
  const uint8_t count[] = {0x11, 0x03, 0xe8};
  const size_t iterations = std::search(record.begin(), record.end(), count, count + 3) - record.begin();
  check(iterations < record.size(), "the record's iteration count");
  for (size_t n = 0; n < record.size(); ++n) {
    if (n > iterations && n < iterations + sizeof count) continue;
    auto bad = record;
    bad[n] ^= 0xff;
    matched += record_matches(bad, "x");
  }
  check(matched == 0, "damaged records match nothing");
  const auto group = unhex(kGroup);
  size_t most = 0, changed = 0;
  for (size_t n = 0; n < group.size(); ++n) {
    auto bad = group;
    bad[n] ^= 0xff;
    const auto users = group_users(bad);
    most = std::max(most, users.size());
    changed += users != group_users(group);
  }
  check(changed && most == 2, "a damaged group names no more users than it lists");
}

// What coreauthd sends for one sheet: the answers, with "correct horse" the password taken.
struct Sheet {
  idroid::acm::Contexts contexts;
  std::vector<uint8_t> id = std::vector<uint8_t>(16, 0x11), out;
  using Answer = idroid::acm::Contexts::Answer;

  Answer send(uint8_t command, const std::vector<uint8_t>& body, uint32_t room = 128) {
    std::vector<uint8_t> v = {'D', 'R', 'C', 'S', command, 0, 0, 2};
    if (command != 0x19) v.insert(v.end(), id.begin(), id.end());
    v.insert(v.end(), body.begin(), body.end());
    return contexts.serve(v.data(), v.size(), room, out,
                          [](const std::string& p) { return p == "correct horse"; });
  }
  std::vector<uint8_t> data_request(uint32_t type, bool size_only) {
    std::vector<uint8_t> v;
    add(v, type);
    v.push_back(size_only);
    return v;
  }
  void give(const std::string& password) {
    send(0x29, data_request(0x0d, false));
    uint8_t key[32];
    std::vector<uint8_t> sealed(1 + 16 + password.size() + 16, 0x5a);
    sealed[0] = 2;
    idroid::acm::transport_key(out.data(), id.data(), key);
    idroid::aks::crypto::aes256_gcm(key, sealed.data() + 1, 16, text(password.c_str()), password.size(), false,
                                    sealed.data() + 17, sealed.data() + 17 + password.size());
    std::vector<uint8_t> body;
    add(body, 7);
    add(body, static_cast<uint32_t>(sealed.size()));
    body.insert(body.end(), sealed.begin(), sealed.end());
    send(0x28, body);
  }
  bool satisfied(const char* policy = "DeviceOwnerAuthentication") {
    std::vector<uint8_t> body(text(policy), text(policy) + strlen(policy) + 1);
    return send(0x03, body) == Answer::kDone && out.size() >= 4 && out[0] == 1;
  }
};

void password_sheet() {
  using Answer = Sheet::Answer;
  const std::vector<uint8_t> seed(32, 0x22);
  Sheet s;
  s.contexts.add(s.id.data(), seed.data());
  check(!s.satisfied() && s.out == std::vector<uint8_t>(128), "a new context satisfies nothing and names no requirement");
  check(s.send(0x29, s.data_request(0x0d, true)) == Answer::kDone && s.out == std::vector<uint8_t>{32, 0, 0, 0} &&
            s.send(0x29, s.data_request(0x0d, false)) == Answer::kDone && s.out == seed, "its seed");
  check(s.send(0x29, s.data_request(0x0d, false), 31) == Answer::kNoRoom, "no room for the seed");
  s.give("wrong");
  check(!s.satisfied() && s.send(0x29, s.data_request(7, false)) == Answer::kNotMine,
        "a wrong password satisfies nothing and is not kept");
  s.give("correct horse");
  check(s.satisfied() && s.out.size() == 20, "the right one satisfies the device owner's policy");
  check(!s.satisfied("DeviceOwnerAuthenticationWithBiometrics"), "but not biometry's");
  check(s.send(0x29, s.data_request(7, false)) == Answer::kDone && s.out.size() == 33 + 13, "it is read back sealed");
  s.id[0] ^= 1;
  check(!s.satisfied(), "another context is not satisfied by it");
  s.id[0] ^= 1;
  s.give("wrong");
  check(!s.satisfied(), "a wrong one after it takes it away");
  s.give("correct horse");
  s.send(0x28, {7, 0, 0, 0, 0, 0, 0, 0});
  check(!s.satisfied(), "so does an empty one");
  s.give("correct horse");
  s.send(0x06, {});
  check(!s.satisfied(), "and removing the credentials");
  check(s.send(0x28, {7, 0, 0, 0, 0xff, 0xff, 0xff, 0xff}) == Answer::kNotMine, "a length past the request is refused");
  s.give("correct horse");
  s.contexts.clear();
  check(!s.satisfied() && s.contexts.size() == 0, "and forgetting them all");
  s.contexts.add(s.id.data(), seed.data());
  s.give("correct horse");
  s.send(0x02, {});
  check(!s.satisfied() && s.contexts.size() == 0, "a deleted context is gone");
  check(s.send(0x19, {0x45, 0, 0, 0}, 18) == Answer::kDone && s.out.size() == 18 && s.out[0] == 32,
        "the pool of disposable contexts has room");
  check(s.send(0x19, {16, 0, 0, 0}) == Answer::kNotMine, "other variables are answered as before");

  for (size_t i = 0; i <= idroid::acm::Contexts::kMax; ++i) {
    s.id.assign(16, static_cast<uint8_t>(i));
    s.contexts.add(s.id.data(), seed.data());
  }
  check(s.contexts.size() == idroid::acm::Contexts::kMax, "no more contexts than the limit");
  s.give("correct horse");
  check(s.satisfied(), "and the newest is one of them");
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

  password_primitives();
  password_records();
  password_sheet();

  if (failures) {
    fprintf(stderr, "acmtest: %d failed\n", failures);
    return 1;
  }
  printf("acmtest: all ok\n");
}
