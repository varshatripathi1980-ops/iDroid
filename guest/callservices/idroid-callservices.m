// SPDX-License-Identifier: GPL-3.0-or-later

// CallKit / callservicesd NSXPC server for iDroid (iOS 27.2.1, 24B156).
// Bridges native Phone cellular call controls (dial, answer, reject, mute, speaker, hang up) to
// ikernel's authenticated call bridge (sysctl net.idroid.call / net.idroid.call.state ->
// --call-socket -> Android CallLink.java -> IdroidInCallService/Telecom) and returns call
// state transitions (including incoming ringing calls for native UI and Dynamic Island) to
// registered iOS clients. FaceTime/video remains disabled.
#import <Foundation/Foundation.h>
#include <dispatch/dispatch.h>
#include <dlfcn.h>
#include <errno.h>
#include <objc/message.h>
#include <objc/runtime.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/sysctl.h>
#include <time.h>
#include <unistd.h>

enum {
  kMaxLoggedMessages = 1024,
  kCallMagic = 0x4C4C4349u,  // 'ICLL'
  kCallVersion = 1,
  kCallNumberBytes = 64,
  kKindDial = 1,
  kKindAnswer = 2,
  kKindReject = 3,
  kKindHangup = 4,
  kKindMute = 5,
  kKindSpeaker = 6,
  kKindState = 100,
  kStateConnecting = 1,
  kStateDialing = 2,
  kStateRinging = 3,
  kStateActive = 4,
  kStateHolding = 5,
  kStateDisconnected = 6,
  kStateFailed = 7,
};

struct CallFrame {
  uint32_t magic;
  uint16_t version;
  uint16_t kind;
  uint64_t session;
  uint64_t sequence;
  uint8_t number[kCallNumberBytes];
  uint16_t state;
  uint16_t flags;
  uint32_t reserved;
};
_Static_assert(sizeof(struct CallFrame) == 96, "CallFrame must match kernel/callbridge.h");

struct CallStateReply {
  uint32_t generation;
  uint32_t reserved;
  struct CallFrame frame;
};
_Static_assert(sizeof(struct CallStateReply) == 104, "CallStateReply must match bsd_sysctl.cpp");

static const char kLogPath[] = "/private/var/logs/idroid-callservices.log";
static const char kTelephonyUtilitiesPath[] =
    "/System/Library/PrivateFrameworks/TelephonyUtilities.framework/TelephonyUtilities";
static const char kCallHistoryPath[] =
    "/System/Library/PrivateFrameworks/CallHistory.framework/CallHistory";
static const char kCallKitPath[] =
    "/System/Library/Frameworks/CallKit.framework/CallKit";

static pthread_mutex_t g_log_lock = PTHREAD_MUTEX_INITIALIZER;
static FILE* g_log;
static unsigned g_logged_messages;

static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;
static uint64_t g_session;
static uint64_t g_seq;
static NSString* g_active_call_uuid;
static uint64_t g_active_call_session;
static BOOL g_active_is_incoming;
static BOOL g_active_ringing;
static BOOL g_active_was_connected;
static NSDate* g_active_start_date;
static NSDate* g_active_connected_date;
static id g_active_handle;
static id g_active_provider;
static int g_active_tu_status;
static char g_active_number[kCallNumberBytes];
static NSMutableArray* g_client_connections;
static NSMutableArray* g_server_connections;
static dispatch_queue_t g_history_queue;
static void* g_call_history_dl;
static id g_ch_manager;

static NSMutableArray* g_retained;
static id g_anon_endpoint;
static id g_telephony_provider;
static id g_receiver_route;
static id g_speaker_route;

static Class g_xpc_listener_cls;
static Class g_xpc_connection_cls;
static Class g_xpc_interface_cls;
static id g_client_iface;
static Protocol* g_client_proto;
static NSDictionary* g_routes_by_id;

static void audit_log(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
static void audit_log(const char* fmt, ...) {
  char ts[32] = "0000-00-00T00:00:00Z";
  time_t now = time(NULL);
  struct tm utc;
  if (gmtime_r(&now, &utc)) strftime(ts, sizeof(ts), "%Y-%m-%dT%H:%M:%SZ", &utc);

  pthread_mutex_lock(&g_log_lock);
  FILE* out = g_log ? g_log : stderr;
  fprintf(out, "%s idroid-callservices: ", ts);
  va_list ap;
  va_start(ap, fmt);
  vfprintf(out, fmt, ap);
  va_end(ap);
  fputc('\n', out);
  fflush(out);
  pthread_mutex_unlock(&g_log_lock);
}

static BOOL take_log_slot(void) {
  pthread_mutex_lock(&g_log_lock);
  BOOL ok = g_logged_messages < kMaxLoggedMessages;
  if (ok) ++g_logged_messages;
  BOOL hit_cap = ok && (g_logged_messages == kMaxLoggedMessages);
  pthread_mutex_unlock(&g_log_lock);
  if (hit_cap) audit_log("message log cap reached (%u)", (unsigned)kMaxLoggedMessages);
  return ok;
}

static void retain_obj(id obj) {
  if (!obj) return;
  if (!g_retained) g_retained = [NSMutableArray new];
  [g_retained addObject:obj];
}

// Allocate and call a single-object initializer (e.g. initWithMachServiceName:) without
// triggering iOS SDK API_UNAVAILABLE errors, keeping ARC ownership exact on arm64e.
static id alloc_init_with_obj(Class cls, const char* init_name, id arg) {
  if (!cls) return nil;
  SEL sel = sel_registerName(init_name);
  id allocated = [cls alloc];
  if (!allocated) return nil;
  if (![allocated respondsToSelector:sel]) return nil;
  void* (*init_fn)(void*, SEL, void*) = (void* (*)(void*, SEL, void*))objc_msgSend;
  return (__bridge_transfer id)init_fn((__bridge_retained void*)allocated, sel, (__bridge void*)arg);
}

static id alloc_init_with_2obj(Class cls, const char* init_name, id arg1, id arg2) {
  if (!cls) return nil;
  SEL sel = sel_registerName(init_name);
  id allocated = [cls alloc];
  if (!allocated) return nil;
  if (![allocated respondsToSelector:sel]) return nil;
  void* (*init_fn)(void*, SEL, void*, void*) = (void* (*)(void*, SEL, void*, void*))objc_msgSend;
  return (__bridge_transfer id)init_fn((__bridge_retained void*)allocated, sel,
                                       (__bridge void*)arg1, (__bridge void*)arg2);
}

static id alloc_init_with_obj_bool(Class cls, const char* init_name, id arg1, BOOL arg2) {
  if (!cls) return nil;
  SEL sel = sel_registerName(init_name);
  id allocated = [cls alloc];
  if (!allocated) return nil;
  if (![allocated respondsToSelector:sel]) return nil;
  void* (*init_fn)(void*, SEL, void*, BOOL) = (void* (*)(void*, SEL, void*, BOOL))objc_msgSend;
  return (__bridge_transfer id)init_fn((__bridge_retained void*)allocated, sel,
                                       (__bridge void*)arg1, arg2);
}

static id alloc_init_with_int_obj(Class cls, const char* init_name, long arg1, id arg2) {
  if (!cls) return nil;
  SEL sel = sel_registerName(init_name);
  id allocated = [cls alloc];
  if (!allocated) return nil;
  if (![allocated respondsToSelector:sel]) return nil;
  void* (*init_fn)(void*, SEL, long, void*) = (void* (*)(void*, SEL, long, void*))objc_msgSend;
  return (__bridge_transfer id)init_fn((__bridge_retained void*)allocated, sel,
                                       arg1, (__bridge void*)arg2);
}

static void call_void_int(id target, const char* sel_name, int arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, int) = (void (*)(id, SEL, int))objc_msgSend;
  fn(target, sel, arg);
}

static int call_int_0(id target, const char* sel_name) {
  if (!target) return 0;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return 0;
  int (*fn)(id, SEL) = (int (*)(id, SEL))objc_msgSend;
  return fn(target, sel);
}

static void call_set_classes(id iface, NSSet* classes, const char* sel_name, NSUInteger arg_idx, BOOL of_reply) {
  if (!iface || !classes || classes.count == 0) return;
  SEL set_sel = sel_registerName("setClasses:forSelector:argumentIndex:ofReply:");
  if (![iface respondsToSelector:set_sel]) return;
  SEL target_sel = sel_registerName(sel_name);
  void (*fn)(id, SEL, id, SEL, NSUInteger, BOOL) =
      (void (*)(id, SEL, id, SEL, NSUInteger, BOOL))objc_msgSend;
  @try {
    fn(iface, set_sel, classes, target_sel, arg_idx, of_reply);
  } @catch (NSException* ex) {
    audit_log("setClasses(%s, arg=%lu) threw %s: %s", sel_name, (unsigned long)arg_idx,
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
  }
}

static void add_class_if_present(NSMutableSet* set, const char* name) {
  Class cls = NSClassFromString([NSString stringWithUTF8String:name]);
  if (cls) [set addObject:cls];
}

static void dump_protocol_methods(const char* name);
static BOOL protocol_has_selector(Protocol* proto, SEL sel);
static NSMethodSignature* protocol_signature_for_selector(Protocol* proto, SEL sel);
static NSString* safe_desc(id obj);

static void configure_client_interface(id iface) {
  if (!iface) return;
  NSMutableSet* call_classes = [NSMutableSet set];
  const char* call_names[] = {
    "NSArray", "NSMutableArray", "NSSet", "NSMutableSet", "NSDictionary", "NSMutableDictionary",
    "NSString", "NSNumber", "NSUUID", "NSDate", "NSData", "NSError", "NSURL",
    "TUCall", "TUProxyCall", "TUCallProvider", "TUHandle", "TUCallDisplayContext",
    "TUDialRequest", "TUCallModel", "TUSenderIdentity", "TUConversationParticipant",
  };
  for (size_t i = 0; i < sizeof(call_names) / sizeof(call_names[0]); ++i)
    add_class_if_present(call_classes, call_names[i]);
  if (protocol_has_selector(g_client_proto, sel_registerName("handleCurrentCallsChanged:callDisconnected:"))) {
    call_set_classes(iface, call_classes, "handleCurrentCallsChanged:callDisconnected:", 0, NO);
    call_set_classes(iface, call_classes, "handleCurrentCallsChanged:callDisconnected:", 1, NO);
  }
  if (protocol_has_selector(g_client_proto, sel_registerName("handleCurrentCallsChanged:callDisconnected:reply:"))) {
    call_set_classes(iface, call_classes, "handleCurrentCallsChanged:callDisconnected:reply:", 0, NO);
    call_set_classes(iface, call_classes, "handleCurrentCallsChanged:callDisconnected:reply:", 1, NO);
  }

  NSMutableSet* route_classes = [NSMutableSet set];
  const char* route_names[] = {
    "NSDictionary", "NSMutableDictionary", "NSArray", "NSSet", "NSString", "NSNumber", "TURoute",
  };
  for (size_t i = 0; i < sizeof(route_names) / sizeof(route_names[0]); ++i)
    add_class_if_present(route_classes, route_names[i]);
  call_set_classes(iface, route_classes, "handleLocalRoutesByUniqueIdentifierUpdated:", 0, NO);
  audit_log("configured client interface classes (call=%lu route=%lu)",
            (unsigned long)call_classes.count, (unsigned long)route_classes.count);
}

static id call_id_0(id target, const char* sel_name) {
  if (!target) return nil;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return nil;
  id (*fn)(id, SEL) = (id (*)(id, SEL))objc_msgSend;
  return fn(target, sel);
}

static id call_id_1(id target, const char* sel_name, id arg) {
  if (!target) return nil;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return nil;
  id (*fn)(id, SEL, id) = (id (*)(id, SEL, id))objc_msgSend;
  return fn(target, sel, arg);
}

static BOOL call_bool_0(id target, const char* sel_name) {
  if (!target) return NO;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return NO;
  BOOL (*fn)(id, SEL) = (BOOL (*)(id, SEL))objc_msgSend;
  return fn(target, sel);
}

static void call_void_0(id target, const char* sel_name) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL) = (void (*)(id, SEL))objc_msgSend;
  fn(target, sel);
}

static void call_void_1(id target, const char* sel_name, id arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, id) = (void (*)(id, SEL, id))objc_msgSend;
  fn(target, sel, arg);
}

static void call_void_2(id target, const char* sel_name, id arg1, id arg2) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, id, id) = (void (*)(id, SEL, id, id))objc_msgSend;
  fn(target, sel, arg1, arg2);
}

static void call_void_bool(id target, const char* sel_name, BOOL arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, BOOL) = (void (*)(id, SEL, BOOL))objc_msgSend;
  fn(target, sel, arg);
}

static void call_void_long(id target, const char* sel_name, long arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, long) = (void (*)(id, SEL, long))objc_msgSend;
  fn(target, sel, arg);
}

static void call_void_uint32(id target, const char* sel_name, uint32_t arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, uint32_t) = (void (*)(id, SEL, uint32_t))objc_msgSend;
  fn(target, sel, arg);
}

static void call_void_double(id target, const char* sel_name, double arg) {
  if (!target) return;
  SEL sel = sel_registerName(sel_name);
  if (![target respondsToSelector:sel]) return;
  void (*fn)(id, SEL, double) = (void (*)(id, SEL, double))objc_msgSend;
  fn(target, sel, arg);
}

static uint32_t resolve_ch_u32(void* handle, const char* sym, uint32_t fallback) {
  if (!handle) return fallback;
  void* p = dlsym(handle, sym);
  if (!p) return fallback;
  uint32_t v = 0;
  memcpy(&v, p, sizeof(v));
  return v;
}

static NSString* resolve_ch_str(void* handle, const char* sym, NSString* fallback) {
  if (!handle) return fallback;
  void** p = (void**)dlsym(handle, sym);
  if (!p || !*p) return fallback;
  id obj = (__bridge id)(*p);
  return [obj isKindOfClass:[NSString class]] ? (NSString*)obj : fallback;
}

static void mask_number(const char* num, char out[kCallNumberBytes]);

static void record_call_history(NSString* uuid, NSString* number, BOOL is_incoming,
                                BOOL was_connected, NSDate* start_date,
                                NSDate* connected_date, NSDate* end_date) {
  if (!uuid || uuid.length == 0 || !number || number.length == 0) return;
  if (!g_history_queue) return;
  NSDate* safe_start = start_date ?: (end_date ?: [NSDate date]);
  NSDate* safe_end = end_date ?: [NSDate date];
  double duration = 0.0;
  if (was_connected && connected_date) {
    duration = [safe_end timeIntervalSinceDate:connected_date];
    if (duration < 0.0) duration = 0.0;
  }
  dispatch_async(g_history_queue, ^{
    @try {
      if (!g_call_history_dl) {
        g_call_history_dl = dlopen(kCallHistoryPath, RTLD_NOW);
        audit_log("callhistory dlopen: %s%s", g_call_history_dl ? "ok" : "failed: ",
                  g_call_history_dl ? "" : (dlerror() ?: "unknown"));
      }
      Class mgr_cls = NSClassFromString(@"CHManager");
      Class rec_cls = NSClassFromString(@"CHRecentCall");
      Class hdl_cls = NSClassFromString(@"CHHandle");
      if (!mgr_cls || !rec_cls) {
        audit_log("callhistory missing classes CHManager=%d CHRecentCall=%d CHHandle=%d",
                  mgr_cls != Nil, rec_cls != Nil, hdl_cls != Nil);
        return;
      }
      if (!g_ch_manager) {
        g_ch_manager = [mgr_cls new];
        audit_log("callhistory CHManager init: %s", g_ch_manager ? "ok" : "nil");
        if (!g_ch_manager) return;
      }
      uint32_t st_in = resolve_ch_u32(g_call_history_dl, "kCHCallStatusConnectedIncoming", 1);
      uint32_t st_out = resolve_ch_u32(g_call_history_dl, "kCHCallStatusConnectedOutgoing", 2);
      uint32_t st_missed = resolve_ch_u32(g_call_history_dl, "kCHCallStatusMissed", 8);
      uint32_t st_cancelled = resolve_ch_u32(g_call_history_dl, "kCHCallStatusCancelled", 16);
      uint32_t type_normal = resolve_ch_u32(g_call_history_dl, "kCHCallTypeNormal", 1);
      NSString* provider = resolve_ch_str(g_call_history_dl, "kCHServiceProviderTelephony",
                                          @"com.apple.Telephony");
      uint32_t call_status = is_incoming
                                 ? (was_connected ? st_in : st_missed)
                                 : (was_connected ? st_out : st_cancelled);

      id rec = [rec_cls new];
      if (!rec) {
        audit_log("callhistory CHRecentCall new returned nil");
        return;
      }
      call_void_1(rec, "setUniqueId:", uuid);
      call_void_1(rec, "setCallerId:", number);
      call_void_1(rec, "setDate:", safe_start);
      call_void_double(rec, "setDuration:", duration);
      call_void_uint32(rec, "setCallType:", type_normal);
      call_void_uint32(rec, "setCallStatus:", call_status);
      call_void_long(rec, "setMediaType:", 1);   // Audio
      call_void_long(rec, "setTtyType:", 0);     // None
      call_void_long(rec, "setHandleType:", 2);  // Phone number
      call_void_1(rec, "setServiceProvider:", provider);
      call_void_bool(rec, "setRead:", (!is_incoming || was_connected));
      call_void_bool(rec, "setOriginated:", !is_incoming);
      call_void_bool(rec, "setAnswered:", was_connected);
      if (hdl_cls) {
        id ch_handle = alloc_init_with_int_obj(hdl_cls, "initWithType:value:", 2, number);
        if (ch_handle) {
          call_void_1(rec, "setRemoteParticipantHandles:", [NSSet setWithObject:ch_handle]);
        }
      }
      if ([g_ch_manager respondsToSelector:sel_registerName("addToCallHistory:")]) {
        call_void_1(g_ch_manager, "addToCallHistory:", rec);
        char masked[kCallNumberBytes];
        mask_number(number.UTF8String, masked);
        audit_log("callhistory recorded uuid=%s num=%s incoming=%d connected=%d dur=%.1f type=%u status=%u",
                  uuid.UTF8String, masked, is_incoming ? 1 : 0, was_connected ? 1 : 0,
                  duration, type_normal, call_status);
      } else {
        audit_log("callhistory CHManager missing addToCallHistory:");
      }
    } @catch (NSException* ex) {
      audit_log("callhistory threw %s: %s",
                ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    }
  });
}

static void dump_protocol_methods(const char* name) {
  Protocol* proto = NSProtocolFromString([NSString stringWithUTF8String:name]);
  if (!proto) {
    audit_log("introspect protocol %s: <missing>", name);
    return;
  }
  unsigned int req_count = 0, opt_count = 0;
  struct objc_method_description* req =
      protocol_copyMethodDescriptionList(proto, YES, YES, &req_count);
  struct objc_method_description* opt =
      protocol_copyMethodDescriptionList(proto, NO, YES, &opt_count);
  audit_log("introspect protocol %s: required=%u optional=%u", name, req_count, opt_count);
  for (unsigned int i = 0; i < req_count; ++i)
    audit_log("  [req] %s | %s", sel_getName(req[i].name), req[i].types ?: "");
  for (unsigned int i = 0; i < opt_count; ++i)
    audit_log("  [opt] %s | %s", sel_getName(opt[i].name), opt[i].types ?: "");
  free(req);
  free(opt);
}

static void dump_matching_class_methods(const char* cls_name, const char* needle) {
  Class cls = NSClassFromString([NSString stringWithUTF8String:cls_name]);
  if (!cls) {
    audit_log("introspect class %s: <missing>", cls_name);
    return;
  }
  unsigned int count = 0;
  Method* methods = class_copyMethodList(object_getClass(cls), &count);
  audit_log("introspect class +%s (%u methods matching '%s')", cls_name, count, needle);
  for (unsigned int i = 0; i < count; ++i) {
    const char* name = sel_getName(method_getName(methods[i]));
    if (!needle[0] || strcasestr(name, needle))
      audit_log("  +%s | %s", name, method_getTypeEncoding(methods[i]) ?: "");
  }
  free(methods);
}

static void dump_matching_instance_methods(const char* cls_name, const char* needle) {
  Class cls = NSClassFromString([NSString stringWithUTF8String:cls_name]);
  if (!cls) {
    audit_log("introspect class %s: <missing>", cls_name);
    return;
  }
  unsigned int count = 0;
  Method* methods = class_copyMethodList(cls, &count);
  audit_log("introspect instance -%s (%u methods matching '%s')", cls_name, count, needle);
  for (unsigned int i = 0; i < count; ++i) {
    const char* name = sel_getName(method_getName(methods[i]));
    if (!needle[0] || strcasestr(name, needle))
      audit_log("  -%s | %s", name, method_getTypeEncoding(methods[i]) ?: "");
  }
  free(methods);
}

static void dump_protocol_recursive_depth(Protocol* proto, int depth) {
  if (!proto || depth > 8) return;
  const char* pname = protocol_getName(proto);
  unsigned int req_count = 0, opt_count = 0;
  struct objc_method_description* req =
      protocol_copyMethodDescriptionList(proto, YES, YES, &req_count);
  struct objc_method_description* opt =
      protocol_copyMethodDescriptionList(proto, NO, YES, &opt_count);
  audit_log("  [proto depth=%d] %s req=%u opt=%u", depth, pname ?: "?", req_count, opt_count);
  for (unsigned int i = 0; i < req_count; ++i) {
    const char* s = sel_getName(req[i].name);
    if (strcasestr(s, "CurrentCalls") || strcasestr(s, "Disconnected") ||
        strcasestr(s, "Reset") || strcasestr(s, "Route") || strcasestr(s, "Status"))
      audit_log("    [req] %s | %s", s, req[i].types ?: "");
  }
  for (unsigned int i = 0; i < opt_count; ++i) {
    const char* s = sel_getName(opt[i].name);
    if (strcasestr(s, "CurrentCalls") || strcasestr(s, "Disconnected") ||
        strcasestr(s, "Reset") || strcasestr(s, "Route") || strcasestr(s, "Status"))
      audit_log("    [opt] %s | %s", s, opt[i].types ?: "");
  }
  free(req);
  free(opt);
  unsigned int pcount = 0;
  Protocol* __unsafe_unretained* list = protocol_copyProtocolList(proto, &pcount);
  for (unsigned int i = 0; i < pcount; ++i) dump_protocol_recursive_depth(list[i], depth + 1);
  free(list);
}

static void dump_protocol_matching(const char* name, const char* const* needles, size_t n) {
  Protocol* proto = NSProtocolFromString([NSString stringWithUTF8String:name]);
  if (!proto) {
    audit_log("introspect protocol %s: <missing>", name);
    return;
  }
  unsigned int req_count = 0, opt_count = 0;
  struct objc_method_description* req =
      protocol_copyMethodDescriptionList(proto, YES, YES, &req_count);
  struct objc_method_description* opt =
      protocol_copyMethodDescriptionList(proto, NO, YES, &opt_count);
  audit_log("introspect protocol %s matching: req=%u opt=%u", name, req_count, opt_count);
  for (unsigned int i = 0; i < req_count; ++i) {
    const char* s = sel_getName(req[i].name);
    for (size_t k = 0; k < n; ++k) {
      if (strcasestr(s, needles[k])) {
        audit_log("  [req] %s | %s", s, req[i].types ?: "");
        break;
      }
    }
  }
  for (unsigned int i = 0; i < opt_count; ++i) {
    const char* s = sel_getName(opt[i].name);
    for (size_t k = 0; k < n; ++k) {
      if (strcasestr(s, needles[k])) {
        audit_log("  [opt] %s | %s", s, opt[i].types ?: "");
        break;
      }
    }
  }
  free(req);
  free(opt);
}

static const char* pid_name(int pid, char buf[256]) {
  buf[0] = '\0';
  if (pid <= 0) {
    snprintf(buf, 256, "pid=%d", pid);
    return buf;
  }
  typedef int (*ProcPidPathFn)(int, void*, uint32_t);
  static ProcPidPathFn fn;
  static int resolved;
  if (!resolved) {
    resolved = 1;
    fn = (ProcPidPathFn)dlsym(RTLD_DEFAULT, "proc_pidpath");
  }
  if (fn && fn(pid, buf, 255) > 0) {
    buf[255] = '\0';
    const char* slash = strrchr(buf, '/');
    return slash ? slash + 1 : buf;
  }
  snprintf(buf, 256, "pid=%d", pid);
  return buf;
}

static void introspect_telephony_utilities(void) {
  void* handle = dlopen(kTelephonyUtilitiesPath, RTLD_NOW);
  audit_log("dlopen TelephonyUtilities: %s%s", handle ? "ok" : "failed: ",
            handle ? "" : (dlerror() ?: "unknown"));
  const char* classes[] = {
    "TUCallProvider",
    "TUCallCapabilitiesState",
    "TUCallCapabilitiesXPCClient",
    "TUCallProviderManagerXPCClient",
    "TUCallCenterXPCClient",
    "TUCallServicesInterface",
    "TUCallServicesClient",
    "TUProxyCall",
    "TURoute",
    "TUHandle",
    "TUAnswerRequest",
    "TUCallDisplayContext",
    "TUCallModel",
    "SBSRemoteAlertDefinition",
  };
  for (size_t i = 0; i < sizeof(classes) / sizeof(classes[0]); ++i) {
    Class c = NSClassFromString([NSString stringWithUTF8String:classes[i]]);
    audit_log("class %s: %s", classes[i], c ? "present" : "missing");
  }
  typedef NSString* (*StatusStrFn)(int);
  StatusStrFn status_str = (StatusStrFn)dlsym(RTLD_DEFAULT, "TUStringForCallStatus");
  if (status_str) {
    for (int st = 0; st <= 7; ++st) {
      NSString* s = status_str(st);
      audit_log("TUStringForCallStatus(%d) = %s", st, s ? s.UTF8String : "<nil>");
    }
  }
  StatusStrFn svc_str = (StatusStrFn)dlsym(RTLD_DEFAULT, "TUStringForCallService");
  if (svc_str) {
    for (int sv = 0; sv <= 4; ++sv) {
      NSString* s = svc_str(sv);
      audit_log("TUStringForCallService(%d) = %s", sv, s ? s.UTF8String : "<nil>");
    }
  }
  dump_matching_class_methods("TUCallServicesInterface", "");
  dump_matching_class_methods("TUCallCenterXPCClient", "");
  dump_matching_class_methods("TUCallServicesXPCClient", "");
  dump_matching_class_methods("TURouteControllerXPCClient", "interface");
  dump_matching_instance_methods("TUCallDisplayContext", "init");
  dump_matching_instance_methods("TUCallDisplayContext", "setName");
  dump_matching_instance_methods("TUCallDisplayContext", "setLabel");
  dump_matching_instance_methods("TUProxyCall", "setService");
  dump_matching_instance_methods("TUProxyCall", "setSupports");
  dump_matching_instance_methods("TUProxyCall", "setOriginat");
  dump_matching_instance_methods("TUProxyCall", "setModel");
  dump_matching_instance_methods("TUProxyCall", "setIs");
  dump_matching_instance_methods("TUProxyCall", "setRemote");
  dump_protocol_methods("TUCallCenterXPCServer");
  dump_protocol_methods("TUCallServicesXPCClient");
  dump_protocol_methods("TUCallCenterXPCClient");
  dump_protocol_methods("TURouteControllerActions");
}

static void introspect_callkit(void) {
  void* handle = dlopen(kCallKitPath, RTLD_NOW);
  audit_log("dlopen CallKit: %s%s", handle ? "ok" : "failed: ",
            handle ? "" : (dlerror() ?: "unknown"));
  if (!handle) return;
  const char* classes[] = {
    "CXProvider", "CXProviderConfiguration", "CXCallUpdate", "CXHandle",
    "CXCallController", "CXCallObserver", "CXTransaction", "CXAction",
    "CXCallAction", "CXStartCallAction", "CXAnswerCallAction", "CXEndCallAction",
    "CXSetMutedCallAction", "CXSetHeldCallAction", "CXPlayDTMFCallAction",
    "CXCallSource", "CXXPCCallSource", "CXCallControllerHostConnection",
    "CXCall", "CXVoipPush", "CXAbstractProvider",
  };
  for (size_t i = 0; i < sizeof(classes) / sizeof(classes[0]); ++i) {
    Class c = NSClassFromString([NSString stringWithUTF8String:classes[i]]);
    audit_log("ck class %s: %s", classes[i], c ? "present" : "missing");
  }
  dump_matching_class_methods("NSXPCInterface", "cx_");
  const char* protos[] = {
    "CXAbstractProviderHostProtocol",
    "CXAbstractProviderVendorProtocol",
    "CXProviderHostProtocol",
    "CXProviderVendorProtocol",
    "CXCallControllerHostProtocol",
    "CXCallControllerVendorProtocol",
    "CXCallSourceUpdates",
    "CXCallSourceDelegate",
    "CXVoipHostProtocol",
    "CXVoipVendorProtocol",
  };
  for (size_t i = 0; i < sizeof(protos) / sizeof(protos[0]); ++i) {
    dump_protocol_methods(protos[i]);
  }
  dump_matching_class_methods("CXProvider", "interface");
  dump_matching_class_methods("CXCallController", "interface");
  dump_matching_class_methods("CXCallSource", "interface");
  dump_matching_class_methods("CXXPCCallSource", "interface");
  dump_matching_instance_methods("CXCall", "set");
  dump_matching_instance_methods("CXProvider", "Audio");
  dump_matching_instance_methods("CXProvider", "handle");
  dump_protocol_recursive_depth(NSProtocolFromString(@"CXProviderVendorProtocol"), 0);
  void* pk = dlopen("/System/Library/Frameworks/PushKit.framework/PushKit", RTLD_NOW);
  audit_log("dlopen PushKit: %s", pk ? "ok" : "missing");
  if (pk) {
    dump_protocol_methods("PKVoIPXPCServer");
    dump_protocol_methods("PKVoIPXPCClient");
  }
}

static NSString* redact_obj_summary(id obj) {
  if (!obj) return @"nil";
  if ([obj isKindOfClass:[NSUUID class]]) return [(NSUUID*)obj UUIDString];
  if ([obj isKindOfClass:[NSNumber class]]) return [obj description];
  if ([obj isKindOfClass:[NSDate class]]) return [obj description];
  if ([obj isKindOfClass:[NSError class]]) {
    NSError* e = (NSError*)obj;
    return [NSString stringWithFormat:@"NSError(domain=%@ code=%ld)", e.domain ?: @"", (long)e.code];
  }
  if ([obj isKindOfClass:[NSString class]]) {
    return [NSString stringWithFormat:@"NSString(len=%lu)", (unsigned long)[(NSString*)obj length]];
  }
  if ([obj isKindOfClass:[NSArray class]]) {
    NSMutableArray* items = [NSMutableArray array];
    for (id x in (NSArray*)obj) [items addObject:NSStringFromClass([x class]) ?: @"?"];
    return [NSString stringWithFormat:@"NSArray(%@)", [items componentsJoinedByString:@","]];
  }
  if ([obj isKindOfClass:[NSDictionary class]]) {
    return [NSString stringWithFormat:@"NSDictionary(count=%lu)", (unsigned long)[(NSDictionary*)obj count]];
  }
  if ([obj isKindOfClass:[NSSet class]]) {
    return [NSString stringWithFormat:@"NSSet(count=%lu)", (unsigned long)[(NSSet*)obj count]];
  }
  NSString* cls = NSStringFromClass([obj class]) ?: @"?";
  SEL actions_sel = sel_registerName("actions");
  if ([obj respondsToSelector:actions_sel]) {
    id acts = call_id_0(obj, "actions");
    if ([acts isKindOfClass:[NSArray class]]) {
      NSMutableArray* names = [NSMutableArray array];
      for (id a in (NSArray*)acts) [names addObject:NSStringFromClass([a class]) ?: @"?"];
      return [NSString stringWithFormat:@"%@(actions=[%@])", cls, [names componentsJoinedByString:@","]];
    }
  }
  return cls;
}

static void log_ck_invocation(const char* tag, NSInvocation* inv) {
  if (!take_log_slot()) return;
  NSMethodSignature* sig = inv.methodSignature;
  NSMutableString* details = [NSMutableString string];
  for (NSUInteger i = 2; i < sig.numberOfArguments; ++i) {
    const char* t = [sig getArgumentTypeAtIndex:i];
    if (i > 2) [details appendString:@", "];
    if (!t) { [details appendString:@"<null>"]; continue; }
    if (t[0] == '@' && t[1] == '?') {
      [details appendString:@"<block>"];
    } else if (t[0] == '@') {
      __unsafe_unretained id obj = nil;
      [inv getArgument:&obj atIndex:i];
      [details appendString:redact_obj_summary(obj)];
    } else if (t[0] == 'B') {
      BOOL b = NO;
      [inv getArgument:&b atIndex:i];
      [details appendFormat:@"BOOL(%d)", b ? 1 : 0];
    } else if (t[0] == 'q' || t[0] == 'i' || t[0] == 'l' || t[0] == 'Q' || t[0] == 'I') {
      long long v = 0;
      [inv getArgument:&v atIndex:i];
      [details appendFormat:@"%s(%lld)", t, v];
    } else {
      [details appendFormat:@"<%s>", t];
    }
  }
  audit_log("%s sel=%s args=[%.1536s]", tag, sel_getName(inv.selector), details.UTF8String);
}

static pthread_mutex_t g_ck_lock = PTHREAD_MUTEX_INITIALIZER;
static NSMutableDictionary<NSNumber*, NSMutableArray*>* g_ck_provider_conns;
static NSMutableDictionary<NSNumber*, NSMutableArray*>* g_ck_ctrl_conns;
static NSMutableDictionary<NSNumber*, NSMutableDictionary<NSString*, id>*>* g_ck_calls;
static NSMutableDictionary<NSNumber*, NSMutableDictionary<NSString*, id>*>* g_ck_call_owner;

enum {
  kTrackNone = 0,
  kTrackTUServer = 1,
  kTrackCKProvider = 2,
  kTrackCKController = 3,
};

static void ck_track_add(int kind, int pid, id conn) {
  if (pid <= 0 || !conn) return;
  NSNumber* key = @(pid);
  pthread_mutex_lock(&g_ck_lock);
  if (kind == kTrackCKProvider) {
    if (!g_ck_provider_conns) g_ck_provider_conns = [NSMutableDictionary new];
    NSMutableArray* list = g_ck_provider_conns[key];
    if (!list) {
      list = [NSMutableArray new];
      g_ck_provider_conns[key] = list;
    }
    [list removeObject:conn];
    [list addObject:conn];
  } else if (kind == kTrackCKController) {
    if (!g_ck_ctrl_conns) g_ck_ctrl_conns = [NSMutableDictionary new];
    NSMutableArray* list = g_ck_ctrl_conns[key];
    if (!list) {
      list = [NSMutableArray new];
      g_ck_ctrl_conns[key] = list;
    }
    [list removeObject:conn];
    [list addObject:conn];
  }
  pthread_mutex_unlock(&g_ck_lock);
}

static void ck_track_remove(NSMutableDictionary<NSNumber*, NSMutableArray*>* map,
                            int pid, id conn) {
  if (!map || pid <= 0 || !conn) return;
  NSNumber* key = @(pid);
  pthread_mutex_lock(&g_ck_lock);
  NSMutableArray* list = map[key];
  if (list) {
    [list removeObject:conn];
    if (list.count == 0) {
      [map removeObjectForKey:key];
      if (map == g_ck_provider_conns) {
        [g_ck_calls removeObjectForKey:key];
        [g_ck_call_owner removeObjectForKey:key];
      }
    }
  }
  pthread_mutex_unlock(&g_ck_lock);
}

static id ck_current_conn(void) {
  if (!g_xpc_connection_cls) return nil;
  return call_id_0((id)g_xpc_connection_cls, "currentConnection");
}

static int ck_current_pid(id* out_conn) {
  id conn = ck_current_conn();
  if (out_conn) *out_conn = conn;
  return conn ? call_int_0(conn, "processIdentifier") : 0;
}

static id ck_build_call(NSUUID* uuid, BOOL outgoing, BOOL has_connected,
                        BOOL has_ended, BOOL on_hold, BOOL has_started_connecting) {
  if (!uuid) return nil;
  Class cls = NSClassFromString(@"CXCall");
  if (!cls) return nil;
  @try {
    id call = alloc_init_with_obj(cls, "initWithUUID:", uuid);
    if (!call) return nil;
    call_void_bool(call, "setOutgoing:", outgoing);
    call_void_bool(call, "setOnHold:", on_hold);
    call_void_bool(call, "setHasConnected:", has_connected);
    call_void_bool(call, "setHasEnded:", has_ended);
    call_void_bool(call, "setHasStartedConnecting:", has_started_connecting);
    NSError* err = nil;
    NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:call
                                             requiringSecureCoding:YES
                                                             error:&err];
    if (!archived) {
      audit_log("ck_build_call: NSSecureCoding failed: %s", safe_desc(err).UTF8String);
      return nil;
    }
    return call;
  } @catch (NSException* ex) {
    audit_log("ck_build_call threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return nil;
  }
}

static id ck_copy_or_create_call(int pid, NSUUID* uuid, BOOL create_outgoing,
                                 BOOL* created_out) {
  if (created_out) *created_out = NO;
  if (pid <= 0 || !uuid) return nil;
  NSNumber* pkey = @(pid);
  NSString* ustr = uuid.UUIDString;
  id call = nil;
  pthread_mutex_lock(&g_ck_lock);
  if (!g_ck_calls) g_ck_calls = [NSMutableDictionary new];
  NSMutableDictionary<NSString*, id>* calls = g_ck_calls[pkey];
  if (!calls) {
    calls = [NSMutableDictionary new];
    g_ck_calls[pkey] = calls;
  }
  call = calls[ustr];
  pthread_mutex_unlock(&g_ck_lock);
  if (!call && create_outgoing) {
    call = ck_build_call(uuid, YES, NO, NO, NO, NO);
    if (call) {
      pthread_mutex_lock(&g_ck_lock);
      if (!g_ck_calls[pkey]) g_ck_calls[pkey] = [NSMutableDictionary new];
      g_ck_calls[pkey][ustr] = call;
      pthread_mutex_unlock(&g_ck_lock);
      if (created_out) *created_out = YES;
    }
  }
  return call;
}

static void ck_store_call(int pid, NSUUID* uuid, id call, id owner_conn) {
  if (pid <= 0 || !uuid || !call) return;
  NSNumber* pkey = @(pid);
  NSString* ustr = uuid.UUIDString;
  pthread_mutex_lock(&g_ck_lock);
  if (!g_ck_calls) g_ck_calls = [NSMutableDictionary new];
  if (!g_ck_calls[pkey]) g_ck_calls[pkey] = [NSMutableDictionary new];
  g_ck_calls[pkey][ustr] = call;
  if (owner_conn) {
    if (!g_ck_call_owner) g_ck_call_owner = [NSMutableDictionary new];
    if (!g_ck_call_owner[pkey]) g_ck_call_owner[pkey] = [NSMutableDictionary new];
    g_ck_call_owner[pkey][ustr] = owner_conn;
  }
  pthread_mutex_unlock(&g_ck_lock);
}

static id ck_remove_call(int pid, NSUUID* uuid) {
  if (pid <= 0 || !uuid) return nil;
  NSNumber* pkey = @(pid);
  NSString* ustr = uuid.UUIDString;
  id call = nil;
  pthread_mutex_lock(&g_ck_lock);
  call = g_ck_calls[pkey][ustr];
  [g_ck_calls[pkey] removeObjectForKey:ustr];
  [g_ck_call_owner[pkey] removeObjectForKey:ustr];
  pthread_mutex_unlock(&g_ck_lock);
  return call;
}

static void ck_notify_controllers(int pid, id call, BOOL remove_it) {
  if (pid <= 0 || !call) return;
  NSNumber* pkey = @(pid);
  NSArray* conns = nil;
  pthread_mutex_lock(&g_ck_lock);
  if (g_ck_ctrl_conns[pkey].count > 0) conns = [g_ck_ctrl_conns[pkey] copy];
  pthread_mutex_unlock(&g_ck_lock);
  if (conns.count == 0) return;
  dispatch_async(dispatch_get_main_queue(), ^{
    for (id conn in conns) {
      @try {
        id proxy = call_id_1(conn, "remoteObjectProxyWithErrorHandler:", (id)^(NSError* err) {
          audit_log("callcontrollerhost pid=%d callback error: %s",
                    pid, safe_desc(err).UTF8String);
        });
        if (!proxy) continue;
        if (remove_it) call_void_1(proxy, "removeCall:", call);
        else call_void_1(proxy, "addOrUpdateCall:", call);
      } @catch (NSException* ex) {
        audit_log("callcontrollerhost pid=%d callback threw %s: %s",
                  pid, ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
      }
    }
  });
}

static BOOL ck_commit_transaction_to_provider(int pid, id transaction, NSUUID* hint_uuid) {
  if (pid <= 0 || !transaction) return NO;
  NSNumber* pkey = @(pid);
  id target = nil;
  pthread_mutex_lock(&g_ck_lock);
  if (hint_uuid) target = g_ck_call_owner[pkey][hint_uuid.UUIDString];
  if (!target && g_ck_provider_conns[pkey].count > 0) {
    target = [g_ck_provider_conns[pkey] lastObject];
  }
  pthread_mutex_unlock(&g_ck_lock);
  if (!target) {
    audit_log("callkit pid=%d commitTransaction: no live callsourcehost conn", pid);
    return NO;
  }
  dispatch_async(dispatch_get_main_queue(), ^{
    @try {
      id proxy = call_id_1(target, "remoteObjectProxyWithErrorHandler:", (id)^(NSError* err) {
        audit_log("callsourcehost pid=%d commitTransaction error: %s",
                  pid, safe_desc(err).UTF8String);
      });
      if (!proxy) return;
      call_void_1(proxy, "commitTransaction:", transaction);
      audit_log("callsourcehost pid=%d sent commitTransaction: %s",
                pid, redact_obj_summary(transaction).UTF8String);
    } @catch (NSException* ex) {
      audit_log("callsourcehost pid=%d commitTransaction threw %s: %s",
                pid, ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    }
  });
  return YES;
}

static NSUUID* ck_apply_transaction_state(int pid, id transaction) {
  NSUUID* first_uuid = nil;
  id actions = transaction ? call_id_0(transaction, "actions") : nil;
  if (![actions isKindOfClass:[NSArray class]]) return nil;
  Class start_cls = NSClassFromString(@"CXStartCallAction");
  Class answer_cls = NSClassFromString(@"CXAnswerCallAction");
  Class end_cls = NSClassFromString(@"CXEndCallAction");
  Class held_cls = NSClassFromString(@"CXSetHeldCallAction");
  for (id action in (NSArray*)actions) {
    id uobj = call_id_0(action, "callUUID");
    NSUUID* uuid = [uobj isKindOfClass:[NSUUID class]] ? (NSUUID*)uobj : nil;
    if (!uuid) continue;
    if (!first_uuid) first_uuid = uuid;
    if (start_cls && [action isKindOfClass:start_cls]) {
      id call = ck_build_call(uuid, YES, NO, NO, NO, NO);
      if (call) {
        ck_store_call(pid, uuid, call, nil);
        ck_notify_controllers(pid, call, NO);
      }
    } else if (answer_cls && [action isKindOfClass:answer_cls]) {
      id call = ck_copy_or_create_call(pid, uuid, NO, NULL);
      if (call) {
        call_void_bool(call, "setHasConnected:", YES);
        ck_notify_controllers(pid, call, NO);
      }
    } else if (held_cls && [action isKindOfClass:held_cls]) {
      id call = ck_copy_or_create_call(pid, uuid, NO, NULL);
      if (call) {
        call_void_bool(call, "setOnHold:", call_bool_0(action, "isOnHold"));
        ck_notify_controllers(pid, call, NO);
      }
    } else if (end_cls && [action isKindOfClass:end_cls]) {
      id call = ck_copy_or_create_call(pid, uuid, NO, NULL);
      if (call) call_void_bool(call, "setHasEnded:", YES);
    }
  }
  return first_uuid;
}

@interface IDroidCallKitProviderServer : NSObject
@property(nonatomic, assign) Protocol* serverProtocol;
@end

@implementation IDroidCallKitProviderServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return self.serverProtocol && protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return self.serverProtocol ? protocol_signature_for_selector(self.serverProtocol, aSelector) : nil;
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_ck_invocation("callsourcehost", anInvocation);
}

- (void)registerWithConfiguration:(id)configuration {
  (void)configuration;
  id conn = nil;
  int pid = ck_current_pid(&conn);
  if (pid > 0 && conn) {
    NSNumber* pkey = @(pid);
    pthread_mutex_lock(&g_ck_lock);
    if (!g_ck_provider_conns) g_ck_provider_conns = [NSMutableDictionary new];
    NSMutableArray* list = g_ck_provider_conns[pkey];
    if (!list) {
      list = [NSMutableArray new];
      g_ck_provider_conns[pkey] = list;
    }
    [list removeObject:conn];
    [list addObject:conn];
    pthread_mutex_unlock(&g_ck_lock);
  }
  if (take_log_slot())
    audit_log("callsourcehost pid=%d registerWithConfiguration: conn=%p",
              pid, (__bridge void*)conn);
}

- (void)requestTransaction:(id)transaction completionHandler:(void (^)(NSError*))completion {
  id conn = nil;
  int pid = ck_current_pid(&conn);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d requestTransaction: %s",
              pid, redact_obj_summary(transaction).UTF8String);
  NSUUID* hint = ck_apply_transaction_state(pid, transaction);
  BOOL ok = ck_commit_transaction_to_provider(pid, transaction, hint);
  if (completion) {
    completion(ok ? nil : [NSError errorWithDomain:@"com.apple.CallKit.error.requesttransaction"
                                              code:1
                                          userInfo:nil]);
  }
}

- (void)actionCompleted:(id)action completionHandler:(void (^)(NSError*))completion {
  int pid = ck_current_pid(NULL);
  NSString* cls = action ? (NSStringFromClass([action class]) ?: @"?") : @"nil";
  id uobj = action ? call_id_0(action, "callUUID") : nil;
  NSUUID* uuid = [uobj isKindOfClass:[NSUUID class]] ? (NSUUID*)uobj : nil;
  BOOL complete = action ? call_bool_0(action, "isComplete") : NO;
  if (take_log_slot())
    audit_log("callsourcehost pid=%d actionCompleted: %s uuid=%s complete=%d",
              pid, cls.UTF8String, uuid ? uuid.UUIDString.UTF8String : "<none>", complete ? 1 : 0);
  if (uuid) {
    Class end_cls = NSClassFromString(@"CXEndCallAction");
    Class start_cls = NSClassFromString(@"CXStartCallAction");
    Class answer_cls = NSClassFromString(@"CXAnswerCallAction");
    if (end_cls && [action isKindOfClass:end_cls]) {
      id call = ck_remove_call(pid, uuid);
      if (call) {
        call_void_bool(call, "setHasEnded:", YES);
        ck_notify_controllers(pid, call, YES);
      }
    } else if (start_cls && [action isKindOfClass:start_cls]) {
      id call = ck_copy_or_create_call(pid, uuid, YES, NULL);
      if (call) {
        call_void_bool(call, "setHasStartedConnecting:", YES);
        ck_notify_controllers(pid, call, NO);
      }
    } else if (answer_cls && [action isKindOfClass:answer_cls]) {
      id call = ck_copy_or_create_call(pid, uuid, NO, NULL);
      if (call) {
        call_void_bool(call, "setHasConnected:", YES);
        ck_notify_controllers(pid, call, NO);
      }
    }
  }
  if (completion) completion(nil);
}

- (void)reportNewIncomingCallWithUUID:(NSUUID*)uuid
                               update:(id)update
                                reply:(void (^)(NSError*))reply {
  (void)update;
  id conn = nil;
  int pid = ck_current_pid(&conn);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportNewIncomingCallWithUUID: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
  if (uuid) {
    id call = ck_build_call(uuid, NO, NO, NO, NO, NO);
    if (call) {
      ck_store_call(pid, uuid, call, conn);
      ck_notify_controllers(pid, call, NO);
    }
  }
  if (reply) reply(nil);
}

- (void)reportNewOutgoingCallWithUUID:(NSUUID*)uuid update:(id)update {
  (void)update;
  id conn = nil;
  int pid = ck_current_pid(&conn);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportNewOutgoingCallWithUUID: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
  if (uuid) {
    id call = ck_build_call(uuid, YES, NO, NO, NO, NO);
    if (call) {
      ck_store_call(pid, uuid, call, conn);
      ck_notify_controllers(pid, call, NO);
    }
  }
}

- (void)reportOutgoingCallWithUUID:(NSUUID*)uuid startedConnectingAtDate:(NSDate*)date {
  (void)date;
  id conn = nil;
  int pid = ck_current_pid(&conn);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportOutgoingConnecting: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
  id call = ck_copy_or_create_call(pid, uuid, YES, NULL);
  if (call) {
    call_void_bool(call, "setHasStartedConnecting:", YES);
    ck_store_call(pid, uuid, call, conn);
    ck_notify_controllers(pid, call, NO);
  }
}

- (void)reportOutgoingCallWithUUID:(NSUUID*)uuid sentInvitationAtDate:(NSDate*)date {
  (void)date;
  int pid = ck_current_pid(NULL);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportOutgoingSentInvitation: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
}

- (void)reportOutgoingCallWithUUID:(NSUUID*)uuid connectedAtDate:(NSDate*)date {
  (void)date;
  id conn = nil;
  int pid = ck_current_pid(&conn);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportOutgoingConnected: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
  id call = ck_copy_or_create_call(pid, uuid, YES, NULL);
  if (call) {
    call_void_bool(call, "setHasStartedConnecting:", YES);
    call_void_bool(call, "setHasConnected:", YES);
    ck_store_call(pid, uuid, call, conn);
    ck_notify_controllers(pid, call, NO);
  }
}

- (void)reportCallWithUUID:(NSUUID*)uuid updated:(id)update {
  (void)update;
  int pid = ck_current_pid(NULL);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportCallUpdated: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
}

- (void)reportCallWithUUID:(NSUUID*)uuid
               endedAtDate:(NSDate*)date
             privateReason:(long long)reason
            failureContext:(id)ctx {
  (void)date;
  (void)ctx;
  int pid = ck_current_pid(NULL);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportCallEnded: %s reason=%lld",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>", reason);
  if (uuid) {
    id call = ck_remove_call(pid, uuid);
    if (call) {
      call_void_bool(call, "setHasEnded:", YES);
      ck_notify_controllers(pid, call, YES);
    }
  }
}

- (void)reportAudioFinishedForCallWithUUID:(NSUUID*)uuid {
  int pid = ck_current_pid(NULL);
  if (take_log_slot())
    audit_log("callsourcehost pid=%d reportAudioFinished: %s",
              pid, uuid ? uuid.UUIDString.UTF8String : "<none>");
}

- (void)reportCallWithUUID:(NSUUID*)uuid receivedDTMFUpdate:(id)dtmf {
  (void)uuid;
  (void)dtmf;
}

- (void)reportCallWithUUID:(NSUUID*)uuid changedMeterLevel:(float)level forDirection:(long long)dir {
  (void)uuid;
  (void)level;
  (void)dir;
}

- (void)reportCallWithUUID:(NSUUID*)uuid changedFrequencyData:(NSData*)data forDirection:(long long)dir {
  (void)uuid;
  (void)data;
  (void)dir;
}

- (void)reportCallWithUUID:(NSUUID*)uuid
     crossDeviceIdentifier:(NSString*)xid
    changedBytesOfDataUsed:(long long)bytes {
  (void)uuid;
  (void)xid;
  (void)bytes;
}

@end

@interface IDroidCallKitControllerServer : NSObject
@property(nonatomic, assign) Protocol* serverProtocol;
@end

@implementation IDroidCallKitControllerServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return self.serverProtocol && protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return self.serverProtocol ? protocol_signature_for_selector(self.serverProtocol, aSelector) : nil;
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_ck_invocation("callcontrollerhost", anInvocation);
}

- (void)requestCalls:(void (^)(NSArray*))reply {
  int pid = ck_current_pid(NULL);
  NSArray* list = @[];
  pthread_mutex_lock(&g_ck_lock);
  if (g_ck_calls[@(pid)].count > 0) list = [g_ck_calls[@(pid)] allValues];
  pthread_mutex_unlock(&g_ck_lock);
  if (take_log_slot())
    audit_log("callcontrollerhost pid=%d requestCalls -> %lu",
              pid, (unsigned long)list.count);
  if (reply) reply(list);
}

- (void)requestTransaction:(id)transaction reply:(void (^)(NSError*))reply {
  int pid = ck_current_pid(NULL);
  if (take_log_slot())
    audit_log("callcontrollerhost pid=%d requestTransaction: %s",
              pid, redact_obj_summary(transaction).UTF8String);
  NSUUID* hint = ck_apply_transaction_state(pid, transaction);
  BOOL ok = ck_commit_transaction_to_provider(pid, transaction, hint);
  if (reply) {
    reply(ok ? nil : [NSError errorWithDomain:@"com.apple.CallKit.error.requesttransaction"
                                         code:1
                                     userInfo:nil]);
  }
}

@end

@interface IDroidVoIPServer : NSObject
@property(nonatomic, assign) Protocol* serverProtocol;
@end

@implementation IDroidVoIPServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return self.serverProtocol && protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return self.serverProtocol ? protocol_signature_for_selector(self.serverProtocol, aSelector) : nil;
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_ck_invocation("callservices-voip", anInvocation);
}

- (void)voipRegister {
  int pid = ck_current_pid(NULL);
  if (take_log_slot()) audit_log("callservices-voip pid=%d voipRegister", pid);
}

- (void)voipUnregister {
  int pid = ck_current_pid(NULL);
  if (take_log_slot()) audit_log("callservices-voip pid=%d voipUnregister", pid);
}

@end

@interface IDroidCallKitProbeServer : NSObject
@property(nonatomic, copy) NSString* tag;
@property(nonatomic, assign) Protocol* serverProtocol;
@end

@implementation IDroidCallKitProbeServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return self.serverProtocol && protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return self.serverProtocol ? protocol_signature_for_selector(self.serverProtocol, aSelector) : nil;
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_ck_invocation(self.tag ? self.tag.UTF8String : "callkit", anInvocation);
}

@end

static BOOL protocol_has_selector_depth(Protocol* proto, SEL sel, int depth) {
  if (!proto || !sel || depth > 8) return NO;
  if (protocol_getMethodDescription(proto, sel, YES, YES).name != NULL) return YES;
  if (protocol_getMethodDescription(proto, sel, NO, YES).name != NULL) return YES;
  unsigned int count = 0;
  Protocol* __unsafe_unretained* list = protocol_copyProtocolList(proto, &count);
  BOOL found = NO;
  for (unsigned int i = 0; i < count; ++i) {
    if (protocol_has_selector_depth(list[i], sel, depth + 1)) {
      found = YES;
      break;
    }
  }
  free(list);
  return found;
}

static BOOL protocol_has_selector(Protocol* proto, SEL sel) {
  return protocol_has_selector_depth(proto, sel, 0);
}

static NSMethodSignature* protocol_signature_depth(Protocol* proto, SEL sel, int depth) {
  if (!proto || !sel || depth > 8) return nil;
  struct objc_method_description desc = protocol_getMethodDescription(proto, sel, YES, YES);
  if (!desc.name) desc = protocol_getMethodDescription(proto, sel, NO, YES);
  if (desc.types) return [NSMethodSignature signatureWithObjCTypes:desc.types];
  unsigned int count = 0;
  Protocol* __unsafe_unretained* list = protocol_copyProtocolList(proto, &count);
  NSMethodSignature* sig = nil;
  for (unsigned int i = 0; i < count; ++i) {
    sig = protocol_signature_depth(list[i], sel, depth + 1);
    if (sig) break;
  }
  free(list);
  return sig;
}

static NSMethodSignature* protocol_signature_for_selector(Protocol* proto, SEL sel) {
  return protocol_signature_depth(proto, sel, 0);
}

static NSString* safe_desc(id obj) {
  if (!obj) return @"nil";
  @try {
    return [obj description] ?: @"<nil desc>";
  } @catch (NSException* ex) {
    return [NSString stringWithFormat:@"<desc exception: %@>", ex.name];
  }
}

static void log_invocation(const char* tag, NSInvocation* inv) {
  if (!take_log_slot()) return;
  NSMethodSignature* sig = inv.methodSignature;
  NSMutableString* details = [NSMutableString string];
  for (NSUInteger i = 2; i < sig.numberOfArguments; ++i) {
    const char* t = [sig getArgumentTypeAtIndex:i];
    if (i > 2) [details appendString:@", "];
    if (!t) {
      [details appendString:@"<nulltype>"];
      continue;
    }
    if (t[0] == '@' && t[1] == '?') {
      [details appendString:@"<block>"];
    } else if (t[0] == '@') {
      __unsafe_unretained id obj = nil;
      [inv getArgument:&obj atIndex:i];
      [details appendFormat:@"%@(%@)", obj ? NSStringFromClass([obj class]) : @"nil",
                            safe_desc(obj)];
    } else if (t[0] == 'B') {
      BOOL b = NO;
      [inv getArgument:&b atIndex:i];
      [details appendFormat:@"BOOL(%d)", b ? 1 : 0];
    } else if (t[0] == 'q' || t[0] == 'i' || t[0] == 'l') {
      long long v = 0;
      [inv getArgument:&v atIndex:i];
      [details appendFormat:@"%s(%lld)", t, v];
    } else {
      [details appendFormat:@"<%s>", t];
    }
  }
  audit_log("%s UNHANDLED sel=%s args=[%.3072s]", tag, sel_getName(inv.selector),
            details.UTF8String);
}

static id find_interface(Protocol* proto, const char* const* candidates, size_t n) {
  for (size_t i = 0; i < n; i += 2) {
    Class cls = NSClassFromString([NSString stringWithUTF8String:candidates[i]]);
    SEL sel = sel_registerName(candidates[i + 1]);
    if (!cls || ![cls respondsToSelector:sel]) continue;
    id (*fn)(Class, SEL) = (id (*)(Class, SEL))objc_msgSend;
    @try {
      id iface = fn(cls, sel);
      if (iface && g_xpc_interface_cls && [iface isKindOfClass:g_xpc_interface_cls]) {
        audit_log("using interface +[%s %s]", candidates[i], candidates[i + 1]);
        return iface;
      }
    } @catch (NSException* ex) {
      audit_log("interface +[%s %s] threw %s: %s", candidates[i], candidates[i + 1],
                ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    }
  }
  if (proto && g_xpc_interface_cls) {
    id iface = call_id_1(g_xpc_interface_cls, "interfaceWithProtocol:", (id)proto);
    if (iface) {
      audit_log("using fallback interfaceWithProtocol:%s", protocol_getName(proto));
      return iface;
    }
  }
  return nil;
}

static const char* kind_name(uint16_t kind) {
  switch (kind) {
    case kKindDial: return "dial";
    case kKindAnswer: return "answer";
    case kKindReject: return "reject";
    case kKindHangup: return "hangup";
    case kKindMute: return "mute";
    case kKindSpeaker: return "speaker";
    case kKindState: return "state";
    default: return "unknown";
  }
}

static const char* state_name(uint16_t state) {
  switch (state) {
    case kStateConnecting: return "connecting";
    case kStateDialing: return "dialing";
    case kStateRinging: return "ringing";
    case kStateActive: return "active";
    case kStateHolding: return "holding";
    case kStateDisconnected: return "disconnected";
    case kStateFailed: return "failed";
    default: return "unknown";
  }
}

static size_t sanitize_number(NSString* raw, char out[kCallNumberBytes]) {
  out[0] = '\0';
  if (!raw || ![raw isKindOfClass:[NSString class]]) return 0;
  const char* s = raw.UTF8String;
  if (!s) return 0;
  size_t n = 0;
  for (size_t i = 0; s[i] != '\0' && n < kCallNumberBytes - 1; ++i) {
    unsigned char c = (unsigned char)s[i];
    if ((c >= '0' && c <= '9') || c == '+' || c == '*' || c == '#' || c == ',' || c == ';') {
      out[n++] = (char)c;
    }
  }
  out[n] = '\0';
  return n;
}

static void mask_number(const char* num, char out[kCallNumberBytes]) {
  size_t len = num ? strlen(num) : 0;
  if (len == 0) {
    snprintf(out, kCallNumberBytes, "<empty>");
  } else if (len <= 4) {
    snprintf(out, kCallNumberBytes, "****");
  } else {
    snprintf(out, kCallNumberBytes, "***%s", num + len - 4);
  }
}

static BOOL send_call_cmd_session(uint64_t session, uint16_t kind, const char* num,
                                    uint16_t flags, int* out_errno) {
  struct CallFrame frame;
  memset(&frame, 0, sizeof(frame));
  frame.magic = kCallMagic;
  frame.version = kCallVersion;
  frame.kind = kind;
  frame.flags = flags;
  pthread_mutex_lock(&g_state_lock);
  if (g_session == 0) g_session = 1;
  uint64_t seq = ++g_seq;
  if (seq == 0) seq = ++g_seq;
  frame.session = session != 0 ? session : g_session;
  frame.sequence = seq;
  pthread_mutex_unlock(&g_state_lock);
  if (num && num[0] != '\0') {
    size_t len = strnlen(num, kCallNumberBytes - 1);
    memcpy(frame.number, num, len);
    frame.number[len] = '\0';
  }
  char masked[kCallNumberBytes];
  mask_number((const char*)frame.number, masked);
  int rc = sysctlbyname("net.idroid.call", NULL, NULL, &frame, sizeof(frame));
  int err = rc == 0 ? 0 : errno;
  if (out_errno) *out_errno = err;
  audit_log("cmd %s sess=0x%llx seq=%llu flags=%u num=%s rc=%d errno=%d",
            kind_name(kind), (unsigned long long)frame.session,
            (unsigned long long)seq, (unsigned)flags, masked, rc, err);
  return rc == 0;
}

static BOOL send_call_cmd(uint16_t kind, const char* num, uint16_t flags, int* out_errno) {
  return send_call_cmd_session(0, kind, num, flags, out_errno);
}

static BOOL copy_owned_active_call(NSString* uuid, BOOL require_uuid, char out[kCallNumberBytes],
                                   uint64_t* out_session, BOOL* out_incoming, BOOL* out_ringing) {
  out[0] = '\0';
  if (out_session) *out_session = 0;
  if (out_incoming) *out_incoming = NO;
  if (out_ringing) *out_ringing = NO;
  pthread_mutex_lock(&g_state_lock);
  BOOL match = (g_active_call_uuid != nil);
  if (match && require_uuid)
    match = (uuid != nil && [uuid isEqualToString:g_active_call_uuid]);
  else if (match && uuid != nil)
    match = [uuid isEqualToString:g_active_call_uuid];
  if (match) {
    memcpy(out, g_active_number, kCallNumberBytes);
    out[kCallNumberBytes - 1] = '\0';
    if (out_session) *out_session = g_active_call_session;
    if (out_incoming) *out_incoming = g_active_is_incoming;
    if (out_ringing) *out_ringing = g_active_ringing;
  }
  pthread_mutex_unlock(&g_state_lock);
  return match;
}

static id build_phone_handle(NSString* number) {
  Class cls = NSClassFromString(@"TUHandle");
  if (!cls) return nil;
  NSString* val = (number && number.length > 0) ? number : @"Unknown";
  // TUHandleTypePhoneNumber == 2
  return alloc_init_with_int_obj(cls, "initWithType:value:", 2, val);
}

static id build_proxy_call(NSString* uuid, id handle, id provider, int tu_status,
                           BOOL is_incoming, NSString* caller_name) {
  if (!uuid || uuid.length == 0) return nil;
  Class cls = NSClassFromString(@"TUProxyCall");
  if (!cls) {
    audit_log("build_proxy_call: TUProxyCall class missing");
    return nil;
  }
  @try {
    id call = alloc_init_with_obj_bool(cls, "initWithUniqueProxyIdentifier:endpointOnCurrentDevice:",
                                       uuid, YES);
    if (!call) {
      audit_log("build_proxy_call: init returned nil");
      return nil;
    }
    call_void_int(call, "setCallStatus:", tu_status);
    call_void_int(call, "setService:", 1);  // TUCallServiceTelephony
    id use_provider = provider ?: g_telephony_provider;
    if (use_provider) call_void_1(call, "setProvider:", use_provider);
    if (handle) call_void_1(call, "setHandle:", handle);
    call_void_bool(call, "setOutgoing:", !is_incoming);
    call_void_bool(call, "setHasSentInvitation:", !is_incoming);
    call_void_bool(call, "setHostedOnCurrentDevice:", YES);
    call_void_bool(call, "setHostOnCurrentDevice:", YES);
    call_void_bool(call, "setEndpointOnCurrentDevice:", YES);
    call_void_bool(call, "setSupportsAudioOnly:", YES);
    call_void_bool(call, "setWantsHoldMusic:", NO);
    if (is_incoming && caller_name && caller_name.length > 0) {
      call_void_1(call, "setCallerNameFromNetwork:", caller_name);
    }
    if (tu_status == 6) {
      call_void_int(call, "setDisconnectedReason:", 2);
      call_void_int(call, "setEndedReason:", 2);
    }
    NSError* err = nil;
    NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:call
                                             requiringSecureCoding:YES
                                                             error:&err];
    if (!archived) {
      audit_log("build_proxy_call(status=%d incoming=%d): NSSecureCoding failed: %s",
                tu_status, is_incoming ? 1 : 0, safe_desc(err).UTF8String);
      return nil;
    }
    audit_log("build_proxy_call(status=%d incoming=%d): ready (%lu bytes) uuid=%s",
              tu_status, is_incoming ? 1 : 0, (unsigned long)archived.length, uuid.UTF8String);
    return call;
  } @catch (NSException* ex) {
    audit_log("build_proxy_call: threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return nil;
  }
}

static int map_tu_status(uint16_t call_state) {
  switch (call_state) {
    case kStateConnecting:
    case kStateDialing: return 3;      // TUCallStatusSending
    case kStateRinging: return 4;      // TUCallStatusIncoming
    case kStateActive: return 1;       // TUCallStatusActive
    case kStateHolding: return 2;      // TUCallStatusHeld
    case kStateDisconnected:
    case kStateFailed: return 6;       // TUCallStatusDisconnected
    default: return 0;
  }
}

static void notify_routes_updated(void) {
  NSDictionary* routes = g_routes_by_id;
  if (!routes || routes.count == 0) return;
  NSArray* server_conns = nil;
  NSArray* anon_conns = nil;
  pthread_mutex_lock(&g_state_lock);
  if (g_server_connections.count > 0) server_conns = [g_server_connections copy];
  if (g_client_connections.count > 0) anon_conns = [g_client_connections copy];
  pthread_mutex_unlock(&g_state_lock);
  SEL sel_routes = sel_registerName("handleLocalRoutesByUniqueIdentifierUpdated:");
  if (!protocol_has_selector(g_client_proto, sel_routes)) return;
  NSArray* groups = @[server_conns ?: @[], anon_conns ?: @[]];
  NSArray* tags = @[@"server-conn", @"anon-conn"];
  for (NSUInteger g = 0; g < 2; ++g) {
    NSString* tag = tags[g];
    for (id conn in groups[g]) {
      @try {
        int pid = call_int_0(conn, "processIdentifier");
        id proxy = call_id_1(conn, "remoteObjectProxyWithErrorHandler:", (id)^(NSError* err) {
          audit_log("route callback %s pid=%d error: %s", tag.UTF8String, pid, safe_desc(err).UTF8String);
        });
        if (!proxy) continue;
        call_void_1(proxy, "handleLocalRoutesByUniqueIdentifierUpdated:", routes);
      } @catch (NSException* ex) {
        audit_log("route callback %s threw %s: %s", tag.UTF8String,
                  ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
      }
    }
  }
}

static void notify_clients_state(uint16_t call_state, uint64_t frame_session, NSString* frame_number) {
  BOOL terminal = (call_state == kStateDisconnected || call_state == kStateFailed);
  int tu_status = map_tu_status(call_state);
  NSArray* server_conns = nil;
  NSArray* anon_conns = nil;
  NSString* uuid = nil;
  NSString* caller_name = nil;
  id handle = nil;
  id provider = nil;
  BOOL is_incoming = NO;
  BOOL had_active = NO;
  BOOL rec_was_connected = NO;
  NSDate* rec_start_date = nil;
  NSDate* rec_connected_date = nil;
  pthread_mutex_lock(&g_state_lock);
  if (call_state == kStateRinging) {
    if (g_active_call_uuid != nil) {
      if (!g_active_is_incoming || g_active_call_session != frame_session) {
        pthread_mutex_unlock(&g_state_lock);
        audit_log("ignoring ringing state while another call is active");
        return;
      }
    } else {
      g_active_call_uuid = [[[NSUUID UUID] UUIDString] copy];
      g_active_call_session = frame_session;
      g_active_is_incoming = YES;
      g_active_ringing = YES;
      g_active_was_connected = NO;
      g_active_start_date = [NSDate date];
      g_active_connected_date = nil;
      g_active_provider = g_telephony_provider;
      g_active_tu_status = tu_status;
      char num_buf[kCallNumberBytes];
      sanitize_number(frame_number, num_buf);
      memcpy(g_active_number, num_buf, kCallNumberBytes);
      NSString* num_str = num_buf[0] ? [NSString stringWithUTF8String:num_buf] : @"";
      g_active_handle = build_phone_handle(num_str);
      char masked[kCallNumberBytes];
      mask_number(num_buf, masked);
      audit_log("incoming call ringing sess=0x%llx uuid=%s num=%s",
                (unsigned long long)frame_session, g_active_call_uuid.UTF8String, masked);
    }
  } else if ((call_state == kStateConnecting || call_state == kStateDialing) && g_active_is_incoming) {
    pthread_mutex_unlock(&g_state_lock);
    return;
  }

  uuid = g_active_call_uuid;
  handle = g_active_handle;
  provider = g_active_provider;
  is_incoming = g_active_is_incoming;
  had_active = (uuid != nil);
  if (had_active) {
    g_active_tu_status = tu_status;
    if (call_state == kStateActive) {
      g_active_ringing = NO;
      if (!g_active_was_connected) {
        g_active_was_connected = YES;
        g_active_connected_date = [NSDate date];
      }
    }
    if (g_active_number[0]) caller_name = [NSString stringWithUTF8String:g_active_number];
    rec_was_connected = g_active_was_connected;
    rec_start_date = g_active_start_date;
    rec_connected_date = g_active_connected_date;
  }
  if (terminal) {
    g_active_call_uuid = nil;
    g_active_call_session = 0;
    g_active_is_incoming = NO;
    g_active_ringing = NO;
    g_active_was_connected = NO;
    g_active_start_date = nil;
    g_active_connected_date = nil;
    g_active_handle = nil;
    g_active_provider = nil;
    g_active_tu_status = 0;
    g_active_number[0] = '\0';
  }
  if (g_server_connections.count > 0) server_conns = [g_server_connections copy];
  if (g_client_connections.count > 0) anon_conns = [g_client_connections copy];
  pthread_mutex_unlock(&g_state_lock);

  audit_log("state -> %s (%u) tu_status=%d incoming=%d uuid=%s server_conns=%lu anon_conns=%lu",
            state_name(call_state), (unsigned)call_state, tu_status, is_incoming ? 1 : 0,
            uuid ? uuid.UTF8String : "<none>",
            (unsigned long)server_conns.count, (unsigned long)anon_conns.count);
  if (terminal && had_active && caller_name.length > 0) {
    record_call_history(uuid, caller_name, is_incoming, rec_was_connected,
                        rec_start_date, rec_connected_date, [NSDate date]);
  }
  if (!had_active || tu_status == 0) return;
  if ((!server_conns || server_conns.count == 0) && (!anon_conns || anon_conns.count == 0)) return;

  id proxy_call = build_proxy_call(uuid, handle, provider, tu_status, is_incoming, caller_name);
  NSArray* current_calls = terminal ? @[] : (proxy_call ? @[proxy_call] : nil);
  if (!terminal && !current_calls) return;
  id disconnected_call = terminal ? proxy_call : nil;

  SEL sel_changed_reply = sel_registerName("handleCurrentCallsChanged:callDisconnected:reply:");
  SEL sel_changed = sel_registerName("handleCurrentCallsChanged:callDisconnected:");
  SEL sel_reset = sel_registerName("resetWithState:");
  BOOL has_changed_reply = protocol_has_selector(g_client_proto, sel_changed_reply);
  BOOL has_changed = protocol_has_selector(g_client_proto, sel_changed);
  BOOL has_reset = protocol_has_selector(g_client_proto, sel_reset);

  if (!has_changed_reply && !has_changed && !has_reset) {
    audit_log("state callback: no known selector on TUCallServicesXPCClient");
    return;
  }

  NSArray* groups = @[server_conns ?: @[], anon_conns ?: @[]];
  NSArray* tags = @[@"server-conn", @"anon-conn"];
  for (NSUInteger g = 0; g < 2; ++g) {
    NSString* tag = tags[g];
    for (id conn in groups[g]) {
      @try {
        int pid = call_int_0(conn, "processIdentifier");
        id proxy = call_id_1(conn, "remoteObjectProxyWithErrorHandler:", (id)^(NSError* err) {
          audit_log("callback %s pid=%d proxy error: %s", tag.UTF8String, pid, safe_desc(err).UTF8String);
        });
        if (!proxy) continue;
        if (has_changed_reply) {
          void (*fn)(id, SEL, id, id, void (^)(void)) =
              (void (*)(id, SEL, id, id, void (^)(void)))objc_msgSend;
          fn(proxy, sel_changed_reply, current_calls, disconnected_call, ^{});
          audit_log("callback %s pid=%d sent handleCurrentCallsChanged:reply: (count=%lu disc=%d)",
                    tag.UTF8String, pid, (unsigned long)current_calls.count, disconnected_call ? 1 : 0);
        } else if (has_changed) {
          call_void_2(proxy, "handleCurrentCallsChanged:callDisconnected:", current_calls, disconnected_call);
          audit_log("callback %s pid=%d sent handleCurrentCallsChanged: (count=%lu disc=%d)",
                    tag.UTF8String, pid, (unsigned long)current_calls.count, disconnected_call ? 1 : 0);
        } else if (has_reset && terminal) {
          call_void_1(proxy, "resetWithState:", @[]);
          audit_log("callback %s pid=%d sent resetWithState:", tag.UTF8String, pid);
        }
      } @catch (NSException* ex) {
        audit_log("callback %s threw %s: %s", tag.UTF8String,
                  ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
      }
    }
  }
}

static void register_client_endpoint(id endpoint) {
  if (!endpoint || !g_xpc_connection_cls) return;
  @try {
    id conn = alloc_init_with_obj(g_xpc_connection_cls, "initWithListenerEndpoint:", endpoint);
    if (!conn) {
      audit_log("client endpoint: initWithListenerEndpoint: returned nil");
      return;
    }
    if (g_client_iface) call_void_1(conn, "setRemoteObjectInterface:", g_client_iface);
    __weak id weak_conn = conn;
    call_void_1(conn, "setInvalidationHandler:", ^{
      id strong_conn = weak_conn;
      pthread_mutex_lock(&g_state_lock);
      if (strong_conn) [g_client_connections removeObject:strong_conn];
      pthread_mutex_unlock(&g_state_lock);
      audit_log("anon-conn=%p invalidated", (__bridge void*)strong_conn);
    });
    call_void_1(conn, "setInterruptionHandler:", ^{
      id strong_conn = weak_conn;
      audit_log("anon-conn=%p interrupted", (__bridge void*)strong_conn);
    });
    pthread_mutex_lock(&g_state_lock);
    if (!g_client_connections) g_client_connections = [NSMutableArray new];
    [g_client_connections addObject:conn];
    unsigned long count = (unsigned long)g_client_connections.count;
    pthread_mutex_unlock(&g_state_lock);
    call_void_0(conn, "resume");
    audit_log("anon-conn=%p pid=%d registered (total=%lu)",
              (__bridge void*)conn, call_int_0(conn, "processIdentifier"), count);
  } @catch (NSException* ex) {
    audit_log("client endpoint threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
  }
}

static void* call_state_thread(void* arg) {
  (void)arg;
  uint32_t seen = 0;
  audit_log("state reader thread started");
  for (;;) {
    struct CallStateReply reply;
    memset(&reply, 0, sizeof(reply));
    size_t len = sizeof(reply);
    int rc = sysctlbyname("net.idroid.call.state", &reply, &len, &seen, sizeof(seen));
    if (rc != 0) {
      int err = errno;
      if (err == ENOENT) {
        audit_log("state reader: call bridge disabled in kernel (ENOENT), exiting");
        break;
      }
      if (err == EAGAIN || err == EINTR) continue;
      audit_log("state reader: sysctl error errno=%d, backing off", err);
      sleep(1);
      continue;
    }
    if (len != sizeof(reply) || reply.frame.magic != kCallMagic || reply.frame.kind != kKindState) {
      audit_log("state reader: unexpected reply len=%zu magic=0x%x kind=%u",
                len, reply.frame.magic, (unsigned)reply.frame.kind);
      continue;
    }
    seen = reply.generation;
    uint16_t st = reply.frame.state;
    uint64_t sess = reply.frame.session;
    char num_copy[kCallNumberBytes];
    size_t nlen = strnlen((const char*)reply.frame.number, kCallNumberBytes - 1);
    memcpy(num_copy, reply.frame.number, nlen);
    num_copy[nlen] = '\0';
    NSString* num_str = nlen > 0 ? [NSString stringWithUTF8String:num_copy] : @"";
    dispatch_async(dispatch_get_main_queue(), ^{
      notify_clients_state(st, sess, num_str);
    });
  }
  return NULL;
}

static id build_route(Class cls, NSString* uid, NSString* name, long device_type, BOOL is_speaker) {
  id route = alloc_init_with_2obj(cls, "initWithUniqueIdentifier:name:", uid, name);
  if (!route) return nil;
  call_void_long(route, "setDeviceType:", device_type);
  call_void_bool(route, "setSpeaker:", is_speaker);
  call_void_bool(route, "setReceiver:", !is_speaker);
  call_void_bool(route, "setCurrentlyPicked:", !is_speaker);
  call_void_bool(route, "setSupportsRelay:", NO);
  NSError* err = nil;
  NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:route
                                           requiringSecureCoding:YES
                                                           error:&err];
  if (!archived) {
    audit_log("build_route(%s): NSSecureCoding failed: %s",
              uid.UTF8String, safe_desc(err).UTF8String);
    return nil;
  }
  return route;
}

static NSDictionary* build_local_routes(void) {
  Class cls = NSClassFromString(@"TURoute");
  if (!cls) {
    audit_log("build_local_routes: TURoute class missing, returning @{}");
    return @{};
  }
  @try {
    // DeviceType values: 0 = unknown, 1 = receiver, 2 = speaker (validated by NSSecureCoding).
    id receiver = build_route(cls, @"receiver", @"iPhone", 1, NO);
    id speaker = build_route(cls, @"speaker", @"Speaker", 2, YES);
    if (receiver && speaker) {
      g_receiver_route = receiver;
      g_speaker_route = speaker;
      audit_log("build_local_routes: advertising receiver + speaker");
      return @{@"receiver": receiver, @"speaker": speaker};
    }
  } @catch (NSException* ex) {
    audit_log("build_local_routes: threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
  }
  return @{};
}

// Fallback protocols containing the exact selectors captured live on iOS 27.2.1 (24B156).
@protocol IDroidCallStateFallback
- (void)setClientCapabilities:(id)capabilities;
- (void)fetchAnonymousXPCEndpoint:(void (^)(id endpoint, NSError* error))reply;
- (void)registerAnonymousXPCEndpoint:(id)endpoint;
- (void)localRoutesByUniqueIdentifier:(void (^)(NSDictionary* routes))reply;
- (void)requestInitialState:(void (^)(NSArray* calls))reply;
- (void)containsRestrictedHandle:(id)handle
             forBundleIdentifier:(NSString*)bundleIdentifier
            performSynchronously:(BOOL)performSynchronously
                           reply:(void (^)(BOOL restricted))reply;
- (void)shouldSuppressInCallStatusBar:(BOOL)suppress;
- (void)shouldAllowRingingCallStatusIndicator:(BOOL)allow;
- (void)enteredForegroundForCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier;
- (void)dialWithRequest:(id)request displayContext:(id)displayContext;
- (void)answerCallWithRequest:(id)request;
- (void)answerCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier;
- (void)setUplinkMuted:(BOOL)muted forCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier;
- (void)disconnectCurrentCallAndActivateHeld;
- (void)disconnectCurrentCall;
- (void)disconnectCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier;
- (void)disconnectAllCalls;
- (void)pickRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier
             shouldWaitUntilAvailable:(BOOL)wait
    forCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier;
- (void)pickLocalRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier
                  shouldWaitUntilAvailable:(BOOL)wait
                  routeSelectionProvenance:(long long)provenance;
- (void)pickRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier
             shouldWaitUntilAvailable:(BOOL)wait
             routeSelectionProvenance:(long long)provenance
                   forRouteController:(id)controller;
- (void)pickRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier;
@end

@protocol IDroidCallProviderFallback
- (void)providersByIdentifier:
    (void (^)(NSDictionary* local, NSDictionary* paired, NSDictionary* defaults))reply;
@end

@interface IDroidCallStateServer : NSObject <IDroidCallStateFallback>
@property(nonatomic, assign) Protocol* serverProtocol;
@end

@implementation IDroidCallStateServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return protocol_signature_for_selector(self.serverProtocol, aSelector);
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_invocation("callstatecontroller", anInvocation);
}

- (void)setClientCapabilities:(id)capabilities {
  if (take_log_slot())
    audit_log("callstatecontroller setClientCapabilities: %.2048s",
              safe_desc(capabilities).UTF8String);
}

- (void)fetchAnonymousXPCEndpoint:(void (^)(id endpoint, NSError* error))reply {
  if (take_log_slot())
    audit_log("callstatecontroller fetchAnonymousXPCEndpoint: returning %p",
              (__bridge void*)g_anon_endpoint);
  if (reply) reply(g_anon_endpoint, nil);
}

- (void)registerAnonymousXPCEndpoint:(id)endpoint {
  if (take_log_slot())
    audit_log("callstatecontroller registerAnonymousXPCEndpoint: %s",
              safe_desc(endpoint).UTF8String);
  register_client_endpoint(endpoint);
}

- (void)localRoutesByUniqueIdentifier:(void (^)(NSDictionary* routes))reply {
  NSDictionary* routes = g_routes_by_id ?: @{};
  if (take_log_slot())
    audit_log("callstatecontroller localRoutesByUniqueIdentifier: count=%lu",
              (unsigned long)routes.count);
  if (reply) reply(routes);
}

- (void)requestInitialState:(void (^)(NSArray* calls))reply {
  NSString* uuid = nil;
  NSString* caller_name = nil;
  id handle = nil;
  id provider = nil;
  BOOL is_incoming = NO;
  int tu_status = 0;
  pthread_mutex_lock(&g_state_lock);
  uuid = g_active_call_uuid;
  handle = g_active_handle;
  provider = g_active_provider;
  is_incoming = g_active_is_incoming;
  tu_status = g_active_tu_status;
  if (g_active_number[0]) caller_name = [NSString stringWithUTF8String:g_active_number];
  pthread_mutex_unlock(&g_state_lock);
  id call = (uuid && tu_status > 0 && tu_status < 6)
                ? build_proxy_call(uuid, handle, provider, tu_status, is_incoming, caller_name)
                : nil;
  NSArray* list = call ? @[call] : @[];
  if (take_log_slot())
    audit_log("callstatecontroller requestInitialState: returning %lu call(s)",
              (unsigned long)list.count);
  if (reply) reply(list);
}

- (void)containsRestrictedHandle:(id)handle
             forBundleIdentifier:(NSString*)bundleIdentifier
            performSynchronously:(BOOL)performSynchronously
                           reply:(void (^)(BOOL restricted))reply {
  if (take_log_slot())
    audit_log("callstatecontroller containsRestrictedHandle: bundle=%s sync=%d -> NO",
              bundleIdentifier ? bundleIdentifier.UTF8String : "<nil>",
              performSynchronously ? 1 : 0);
  if (reply) reply(NO);
}

- (void)shouldSuppressInCallStatusBar:(BOOL)suppress {
  if (take_log_slot())
    audit_log("callstatecontroller shouldSuppressInCallStatusBar: %d", suppress ? 1 : 0);
}

- (void)shouldAllowRingingCallStatusIndicator:(BOOL)allow {
  if (take_log_slot())
    audit_log("callstatecontroller shouldAllowRingingCallStatusIndicator: %d", allow ? 1 : 0);
}

- (void)enteredForegroundForCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier {
  if (take_log_slot())
    audit_log("callstatecontroller enteredForeground: uuid=%s",
              uniqueProxyIdentifier ? uniqueProxyIdentifier.UTF8String : "<nil>");
}

- (void)dialWithRequest:(id)request displayContext:(id)displayContext {
  (void)displayContext;
  if (!request) {
    audit_log("dialWithRequest: nil request");
    return;
  }
  if (call_bool_0(request, "isVideo")) {
    audit_log("dialWithRequest: rejecting video/FaceTime request");
    dispatch_async(dispatch_get_main_queue(), ^{ notify_clients_state(kStateFailed, 0, @""); });
    return;
  }
  id uuid_obj = call_id_0(request, "uniqueProxyIdentifier");
  NSString* uuid = [uuid_obj isKindOfClass:[NSString class]] ? (NSString*)uuid_obj : nil;
  if (!uuid || uuid.length == 0) {
    audit_log("dialWithRequest: missing uniqueProxyIdentifier");
    return;
  }

  NSString* raw_value = nil;
  id picked_handle = nil;
  id handles = call_id_0(request, "handles");
  if ([handles respondsToSelector:@selector(countByEnumeratingWithState:objects:count:)]) {
    for (id handle in handles) {
      id val = call_id_0(handle, "value");
      if ([val isKindOfClass:[NSString class]]) {
        raw_value = (NSString*)val;
        picked_handle = handle;
        break;
      }
    }
  }
  char num[kCallNumberBytes];
  size_t len = sanitize_number(raw_value, num);
  if (len == 0) {
    audit_log("dialWithRequest: empty or invalid phone number");
    return;
  }
  id req_provider = call_id_0(request, "provider");
  BOOL busy = NO;
  pthread_mutex_lock(&g_state_lock);
  if (g_active_call_uuid != nil) {
    busy = YES;
  } else {
    g_active_call_uuid = [uuid copy];
    g_active_call_session = g_session;
    g_active_is_incoming = NO;
    g_active_ringing = NO;
    g_active_was_connected = NO;
    g_active_start_date = [NSDate date];
    g_active_connected_date = nil;
    g_active_handle = picked_handle;
    g_active_provider = req_provider;
    g_active_tu_status = 3;
    memcpy(g_active_number, num, kCallNumberBytes);
  }
  pthread_mutex_unlock(&g_state_lock);
  if (busy) {
    audit_log("dialWithRequest: rejecting dial while an outgoing call is already active");
    return;
  }

  int err = 0;
  if (!send_call_cmd(kKindDial, num, 0, &err)) {
    audit_log("dialWithRequest: failed to send dial command (errno=%d)", err);
    dispatch_async(dispatch_get_main_queue(), ^{ notify_clients_state(kStateFailed, 0, @""); });
  }
}

- (void)sendAnswer:(const char*)reason uuid:(NSString*)uuid requireUUID:(BOOL)require_uuid {
  char num[kCallNumberBytes];
  uint64_t sess = 0;
  BOOL is_incoming = NO;
  BOOL is_ringing = NO;
  if (!copy_owned_active_call(uuid, require_uuid, num, &sess, &is_incoming, &is_ringing) || !is_incoming) {
    audit_log("%s: ignoring answer for non-owned/non-incoming call uuid=%s",
              reason, uuid ? uuid.UTF8String : "<nil>");
    return;
  }
  int err = 0;
  if (!send_call_cmd_session(sess, kKindAnswer, num, 0, &err)) {
    audit_log("%s: answer send failed (errno=%d)", reason, err);
  }
}

- (void)answerCallWithRequest:(id)request {
  id uuid_obj = request ? call_id_0(request, "uniqueProxyIdentifier") : nil;
  NSString* uuid = [uuid_obj isKindOfClass:[NSString class]] ? (NSString*)uuid_obj : nil;
  [self sendAnswer:"answerCallWithRequest" uuid:uuid requireUUID:(uuid != nil && uuid.length > 0)];
}

- (void)answerCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier {
  [self sendAnswer:"answerCallWithUniqueProxyIdentifier" uuid:uniqueProxyIdentifier requireUUID:YES];
}

- (void)setUplinkMuted:(BOOL)muted forCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier {
  char num[kCallNumberBytes];
  uint64_t sess = 0;
  if (!copy_owned_active_call(uniqueProxyIdentifier, YES, num, &sess, NULL, NULL)) {
    audit_log("setUplinkMuted: ignoring non-owned call uuid=%s",
              uniqueProxyIdentifier ? uniqueProxyIdentifier.UTF8String : "<nil>");
    return;
  }
  int err = 0;
  send_call_cmd_session(sess, kKindMute, num, muted ? 1 : 0, &err);
}

- (void)sendHangup:(const char*)reason uuid:(NSString*)uuid requireUUID:(BOOL)require_uuid {
  char num[kCallNumberBytes];
  uint64_t sess = 0;
  BOOL is_incoming = NO;
  BOOL is_ringing = NO;
  if (!copy_owned_active_call(uuid, require_uuid, num, &sess, &is_incoming, &is_ringing)) {
    audit_log("%s: ignoring hangup for non-owned call uuid=%s",
              reason, uuid ? uuid.UTF8String : "<nil>");
    return;
  }
  uint16_t kind = (is_incoming && is_ringing) ? kKindReject : kKindHangup;
  int err = 0;
  if (!send_call_cmd_session(sess, kind, num, 0, &err)) {
    audit_log("%s: %s send failed (errno=%d), clearing UI state", reason, kind_name(kind), err);
    dispatch_async(dispatch_get_main_queue(), ^{ notify_clients_state(kStateDisconnected, sess, @""); });
  }
}

- (void)disconnectCurrentCallAndActivateHeld {
  [self sendHangup:"disconnectCurrentCallAndActivateHeld" uuid:nil requireUUID:NO];
}

- (void)disconnectCurrentCall {
  [self sendHangup:"disconnectCurrentCall" uuid:nil requireUUID:NO];
}

- (void)disconnectCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier {
  [self sendHangup:"disconnectCallWithUniqueProxyIdentifier" uuid:uniqueProxyIdentifier requireUUID:YES];
}

- (void)disconnectAllCalls {
  [self sendHangup:"disconnectAllCalls" uuid:nil requireUUID:NO];
}

- (void)pickRouteID:(NSString*)uniqueIdentifier
               uuid:(NSString*)uuid
        requireUUID:(BOOL)require_uuid {
  char num[kCallNumberBytes];
  uint64_t sess = 0;
  if (!copy_owned_active_call(uuid, require_uuid, num, &sess, NULL, NULL)) {
    audit_log("pickRoute: ignoring route change for non-owned call uuid=%s",
              uuid ? uuid.UTF8String : "<nil>");
    return;
  }
  BOOL speaker = uniqueIdentifier &&
                 [uniqueIdentifier rangeOfString:@"speaker" options:NSCaseInsensitiveSearch].location != NSNotFound;
  call_void_bool(g_speaker_route, "setCurrentlyPicked:", speaker);
  call_void_bool(g_receiver_route, "setCurrentlyPicked:", !speaker);
  int err = 0;
  audit_log("pickRoute id=%s speaker=%d",
            uniqueIdentifier ? uniqueIdentifier.UTF8String : "<nil>", speaker ? 1 : 0);
  send_call_cmd_session(sess, kKindSpeaker, num, speaker ? 1 : 0, &err);
  dispatch_async(dispatch_get_main_queue(), ^{ notify_routes_updated(); });
}

- (void)pickRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier
             shouldWaitUntilAvailable:(BOOL)wait
             routeSelectionProvenance:(long long)provenance
                   forRouteController:(id)controller {
  (void)wait;
  (void)provenance;
  (void)controller;
  [self pickRouteID:uniqueIdentifier uuid:nil requireUUID:NO];
}

- (void)pickRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier
             shouldWaitUntilAvailable:(BOOL)wait
    forCallWithUniqueProxyIdentifier:(NSString*)uniqueProxyIdentifier {
  (void)wait;
  [self pickRouteID:uniqueIdentifier uuid:uniqueProxyIdentifier requireUUID:YES];
}

- (void)pickLocalRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier
                  shouldWaitUntilAvailable:(BOOL)wait
                  routeSelectionProvenance:(long long)provenance {
  (void)wait;
  (void)provenance;
  [self pickRouteID:uniqueIdentifier uuid:nil requireUUID:NO];
}

- (void)pickRouteWithUniqueIdentifier:(NSString*)uniqueIdentifier {
  [self pickRouteID:uniqueIdentifier uuid:nil requireUUID:NO];
}

@end

static id build_telephony_provider(void) {
  Class cls = NSClassFromString(@"TUCallProvider");
  if (!cls) {
    audit_log("build_telephony_provider: TUCallProvider class missing");
    return nil;
  }
  @try {
    id provider = alloc_init_with_obj(cls, "initWithIdentifier:", @"com.apple.coretelephony");
    if (!provider) {
      audit_log("build_telephony_provider: initWithIdentifier: returned nil");
      return nil;
    }
    call_void_1(provider, "setLocalizedName:", @"Phone");
    call_void_1(provider, "setBundleIdentifier:", @"com.apple.mobilephone");
    call_void_bool(provider, "setSupportsAudioOnly:", YES);
    call_void_bool(provider, "setSupportsRecents:", YES);
    call_void_bool(provider, "setSupportsEmergency:", NO);
    call_void_bool(provider, "setSupportsVoicemail:", NO);
    // TUHandleTypePhoneNumber == 2
    call_void_1(provider, "setSupportedHandleTypes:", [NSSet setWithObject:@2]);
    NSError* err = nil;
    NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:provider
                                             requiringSecureCoding:YES
                                                             error:&err];
    if (!archived) {
      audit_log("build_telephony_provider: NSSecureCoding failed: %s",
                safe_desc(err).UTF8String);
      return nil;
    }
    audit_log("build_telephony_provider: ready (%lu bytes)", (unsigned long)archived.length);
    return provider;
  } @catch (NSException* ex) {
    audit_log("build_telephony_provider: threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return nil;
  }
}

@protocol IDroidCallCapabilitiesFallback
- (void)callCapabilitiesState:(void (^)(id state))reply;
@end

static id build_call_capabilities_state(void) {
  Class cls = NSClassFromString(@"TUCallCapabilitiesState");
  if (!cls) {
    audit_log("build_call_capabilities_state: TUCallCapabilitiesState class missing");
    return nil;
  }
  @try {
    id state = [cls new];
    if (!state) {
      audit_log("build_call_capabilities_state: new returned nil");
      return nil;
    }
    call_void_bool(state, "setSupportsTelephonyCalls:", YES);
    call_void_bool(state, "setSupportsDisplayingTelephonyCalls:", YES);
    call_void_bool(state, "setSupportsPrimaryCalling:", YES);
    call_void_bool(state, "setSupportsBasebandCalling:", YES);
    call_void_bool(state, "setSupportsCellularData:", YES);
    call_void_bool(state, "setCanAttemptTelephonyCallsWithoutCellularConnection:", YES);
    call_void_bool(state, "setSupportsRelayCalling:", NO);
    call_void_bool(state, "setRelayCallingEnabled:", NO);
    call_void_bool(state, "setSupportsFaceTimeAudioCalls:", NO);
    call_void_bool(state, "setSupportsFaceTimeVideoCalls:", NO);
    call_void_bool(state, "setSupportsDisplayingFaceTimeAudioCalls:", NO);
    call_void_bool(state, "setSupportsDisplayingFaceTimeVideoCalls:", NO);
    call_void_bool(state, "setAccountsMatchForSecondaryCalling:", NO);
    call_void_bool(state, "setAccountsSupportSecondaryCalling:", NO);
    call_void_bool(state, "setSupportsEmergencyCalling:", NO);
    NSError* err = nil;
    NSData* archived = [NSKeyedArchiver archivedDataWithRootObject:state
                                             requiringSecureCoding:YES
                                                             error:&err];
    if (!archived) {
      audit_log("build_call_capabilities_state: NSSecureCoding failed: %s",
                safe_desc(err).UTF8String);
      return nil;
    }
    audit_log("build_call_capabilities_state: ready (%lu bytes)", (unsigned long)archived.length);
    return state;
  } @catch (NSException* ex) {
    audit_log("build_call_capabilities_state: threw %s: %s",
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return nil;
  }
}

@interface IDroidCallCapabilitiesServer : NSObject <IDroidCallCapabilitiesFallback>
@property(nonatomic, assign) Protocol* serverProtocol;
@property(nonatomic, strong) id capabilitiesState;
@end

@implementation IDroidCallCapabilitiesServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return protocol_signature_for_selector(self.serverProtocol, aSelector);
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_invocation("callcapabilities", anInvocation);
}

- (void)callCapabilitiesState:(void (^)(id state))reply {
  if (take_log_slot())
    audit_log("callcapabilities callCapabilitiesState: returning %s",
              self.capabilitiesState ? "TUCallCapabilitiesState" : "nil");
  if (reply) reply(self.capabilitiesState);
}

@end

@interface IDroidCallProviderServer : NSObject <IDroidCallProviderFallback>
@property(nonatomic, assign) Protocol* serverProtocol;
@property(nonatomic, strong) id telephonyProvider;
@end

@implementation IDroidCallProviderServer

- (BOOL)respondsToSelector:(SEL)aSelector {
  if ([super respondsToSelector:aSelector]) return YES;
  return protocol_has_selector(self.serverProtocol, aSelector);
}

- (NSMethodSignature*)methodSignatureForSelector:(SEL)aSelector {
  NSMethodSignature* sig = [super methodSignatureForSelector:aSelector];
  if (sig) return sig;
  return protocol_signature_for_selector(self.serverProtocol, aSelector);
}

- (void)forwardInvocation:(NSInvocation*)anInvocation {
  log_invocation("callprovidermanager", anInvocation);
}

- (void)providersByIdentifier:
    (void (^)(NSDictionary* local, NSDictionary* paired, NSDictionary* defaults))reply {
  NSDictionary* local =
      self.telephonyProvider ? @{@"com.apple.coretelephony": self.telephonyProvider} : @{};
  if (take_log_slot())
    audit_log("callprovidermanager providersByIdentifier: local=%lu paired=0 default=0",
              (unsigned long)local.count);
  if (reply) reply(local, @{}, @{});
}

@end

@interface IDroidListenerDelegate : NSObject
@property(nonatomic, copy) NSString* serviceName;
@property(nonatomic, strong) id exportedInterface;
@property(nonatomic, strong) id exportedObject;
@property(nonatomic, strong) id remoteInterface;
@property(nonatomic, assign) int trackKind;
@end

@implementation IDroidListenerDelegate

- (BOOL)listener:(id)listener shouldAcceptNewConnection:(id)conn {
  (void)listener;
  int pid = call_int_0(conn, "processIdentifier");
  char pname[256];
  const char* pn = pid_name(pid, pname);
  audit_log("nsxpc %s accepted conn=%p pid=%d (%s)",
            self.serviceName.UTF8String, (__bridge void*)conn, pid, pn);
  if (!self.exportedInterface || !self.exportedObject) {
    audit_log("nsxpc %s missing exported interface/object", self.serviceName.UTF8String);
    return NO;
  }
  @try {
    call_void_1(conn, "setExportedInterface:", self.exportedInterface);
    call_void_1(conn, "setExportedObject:", self.exportedObject);
    if (self.remoteInterface) call_void_1(conn, "setRemoteObjectInterface:", self.remoteInterface);
    int track = self.trackKind;
    __weak id weak_conn = conn;
    if (track == kTrackTUServer) {
      pthread_mutex_lock(&g_state_lock);
      if (!g_server_connections) g_server_connections = [NSMutableArray new];
      [g_server_connections addObject:conn];
      pthread_mutex_unlock(&g_state_lock);
    } else if (track == kTrackCKProvider) {
      ck_track_add(kTrackCKProvider, pid, conn);
    } else if (track == kTrackCKController) {
      ck_track_add(kTrackCKController, pid, conn);
    }
    NSString* svc = self.serviceName;
    void* conn_ptr = (__bridge void*)conn;
    call_void_1(conn, "setInterruptionHandler:", ^{
      audit_log("nsxpc %s conn=%p pid=%d interrupted", svc.UTF8String, conn_ptr, pid);
    });
    call_void_1(conn, "setInvalidationHandler:", ^{
      id strong_conn = weak_conn;
      if (track == kTrackTUServer) {
        pthread_mutex_lock(&g_state_lock);
        if (strong_conn) [g_server_connections removeObject:strong_conn];
        pthread_mutex_unlock(&g_state_lock);
      } else if (track == kTrackCKProvider) {
        ck_track_remove(g_ck_provider_conns, pid, strong_conn);
      } else if (track == kTrackCKController) {
        ck_track_remove(g_ck_ctrl_conns, pid, strong_conn);
      }
      audit_log("nsxpc %s conn=%p pid=%d invalidated", svc.UTF8String, conn_ptr, pid);
    });
    call_void_0(conn, "resume");
    return YES;
  } @catch (NSException* ex) {
    audit_log("nsxpc %s accept threw %s: %s", self.serviceName.UTF8String,
              ex.name.UTF8String ?: "", ex.reason.UTF8String ?: "");
    return NO;
  }
}

@end

static void start_nsxpc_service(NSString* name, id exported_interface, id exported_object,
                                id remote_interface, int track_kind) {
  id listener = alloc_init_with_obj(g_xpc_listener_cls, "initWithMachServiceName:", name);
  if (!listener) {
    audit_log("nsxpc cannot create listener for %s", name.UTF8String);
    return;
  }
  IDroidListenerDelegate* delegate = [IDroidListenerDelegate new];
  delegate.serviceName = name;
  delegate.exportedInterface = exported_interface;
  delegate.exportedObject = exported_object;
  delegate.remoteInterface = remote_interface;
  delegate.trackKind = track_kind;
  call_void_1(listener, "setDelegate:", delegate);
  call_void_0(listener, "resume");
  retain_obj(delegate);
  retain_obj(listener);
  audit_log("nsxpc registered %s", name.UTF8String);
}

int main(void) {
  @autoreleasepool {
    g_log = fopen(kLogPath, "a");
    if (sysctlbyname("net.idroid.call", NULL, NULL, NULL, 0) != 0 && errno == ENOENT) {
      audit_log("call bridge disabled in kernel (ENOENT), exiting cleanly");
      return 0;
    }
    arc4random_buf(&g_session, sizeof(g_session));
    if (g_session == 0) g_session = 1;
    audit_log("starting pid=%d session=0x%llx log=%s",
              (int)getpid(), (unsigned long long)g_session, g_log ? kLogPath : "<stderr>");

    g_xpc_listener_cls = NSClassFromString(@"NSXPCListener");
    g_xpc_connection_cls = NSClassFromString(@"NSXPCConnection");
    g_xpc_interface_cls = NSClassFromString(@"NSXPCInterface");
    audit_log("NSXPCListener=%s NSXPCConnection=%s NSXPCInterface=%s",
              g_xpc_listener_cls ? "present" : "missing",
              g_xpc_connection_cls ? "present" : "missing",
              g_xpc_interface_cls ? "present" : "missing");

    introspect_telephony_utilities();
    g_history_queue = dispatch_queue_create("dev.idroid.callservices.history", DISPATCH_QUEUE_SERIAL);
    g_routes_by_id = build_local_routes();
    retain_obj(g_routes_by_id);

    g_client_proto = NSProtocolFromString(@"TUCallServicesXPCClient");
    static const char* const kClientIfaceCandidates[] = {
      "TUCallServicesXPCClient", "callServicesClientXPCInterface",
      "TUCallServicesInterface", "callServicesClientXPCInterface",
      "TUCallServicesXPCClient", "clientXPCInterface",
      "TUCallServicesInterface", "clientXPCInterface",
    };
    g_client_iface = find_interface(
        g_client_proto, kClientIfaceCandidates,
        sizeof(kClientIfaceCandidates) / sizeof(kClientIfaceCandidates[0]));
    configure_client_interface(g_client_iface);
    retain_obj(g_client_iface);

    id anon_listener = call_id_0(g_xpc_listener_cls, "anonymousListener");
    IDroidCallStateServer* state_server = [IDroidCallStateServer new];
    Protocol* state_proto = NSProtocolFromString(@"TUCallServicesXPCServer");
    state_server.serverProtocol = state_proto ?: @protocol(IDroidCallStateFallback);

    static const char* const kStateIfaceCandidates[] = {
      "TUCallServicesXPCClient", "callServicesServerXPCInterface",
      "TUCallServicesInterface", "callServicesServerXPCInterface",
      "TUCallServicesXPCClient", "serverXPCInterface",
      "TUCallServicesInterface", "serverXPCInterface",
    };
    id state_iface = find_interface(
        state_server.serverProtocol, kStateIfaceCandidates,
        sizeof(kStateIfaceCandidates) / sizeof(kStateIfaceCandidates[0]));

    if (anon_listener && state_iface) {
      IDroidListenerDelegate* anon_del = [IDroidListenerDelegate new];
      anon_del.serviceName = @"anonymous-callstate";
      anon_del.exportedInterface = state_iface;
      anon_del.exportedObject = state_server;
      anon_del.remoteInterface = g_client_iface;
      call_void_1(anon_listener, "setDelegate:", anon_del);
      call_void_0(anon_listener, "resume");
      g_anon_endpoint = call_id_0(anon_listener, "endpoint");
      retain_obj(anon_del);
      retain_obj(anon_listener);
      retain_obj(g_anon_endpoint);
      audit_log("anonymous listener ready endpoint=%p", (__bridge void*)g_anon_endpoint);
    }

    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.callstatecontroller",
                        state_iface, state_server, g_client_iface, kTrackTUServer);

    IDroidCallProviderServer* provider_server = [IDroidCallProviderServer new];
    Protocol* provider_proto = NSProtocolFromString(@"TUCallProviderManagerXPCServer");
    provider_server.serverProtocol = provider_proto ?: @protocol(IDroidCallProviderFallback);
    g_telephony_provider = build_telephony_provider();
    provider_server.telephonyProvider = g_telephony_provider;

    static const char* const kProviderIfaceCandidates[] = {
      "TUCallProviderManagerXPCClient", "callProviderManagerServerXPCInterface",
      "TUCallProviderManager", "callProviderManagerServerXPCInterface",
      "TUCallProviderManagerXPCClient", "serverXPCInterface",
      "TUCallProviderManager", "serverXPCInterface",
    };
    id provider_iface = find_interface(
        provider_server.serverProtocol, kProviderIfaceCandidates,
        sizeof(kProviderIfaceCandidates) / sizeof(kProviderIfaceCandidates[0]));

    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.callprovidermanager",
                        provider_iface, provider_server, nil, kTrackNone);

    IDroidCallCapabilitiesServer* caps_server = [IDroidCallCapabilitiesServer new];
    Protocol* caps_proto = NSProtocolFromString(@"TUCallCapabilitiesXPCServer");
    caps_server.serverProtocol = caps_proto ?: @protocol(IDroidCallCapabilitiesFallback);
    caps_server.capabilitiesState = build_call_capabilities_state();

    static const char* const kCapsIfaceCandidates[] = {
      "TUCallCapabilitiesXPCClient", "callCapabilitiesServerXPCInterface",
      "TUCallCapabilities", "callCapabilitiesServerXPCInterface",
      "TUCallCapabilitiesXPCClient", "serverXPCInterface",
      "TUCallCapabilities", "serverXPCInterface",
    };
    id caps_iface = find_interface(
        caps_server.serverProtocol, kCapsIfaceCandidates,
        sizeof(kCapsIfaceCandidates) / sizeof(kCapsIfaceCandidates[0]));

    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.callcapabilities",
                        caps_iface, caps_server, nil, kTrackNone);

    introspect_callkit();

    IDroidCallKitProviderServer* ck_source_server = [IDroidCallKitProviderServer new];
    Protocol* ck_src_host_proto = NSProtocolFromString(@"CXProviderHostProtocol");
    Protocol* ck_src_vendor_proto = NSProtocolFromString(@"CXProviderVendorProtocol");
    ck_source_server.serverProtocol = ck_src_host_proto;
    static const char* const kCkSrcHostCands[] = {
      "NSXPCInterface", "cx_providerHostInterface",
    };
    static const char* const kCkSrcVendorCands[] = {
      "NSXPCInterface", "cx_providerVendorInterface",
    };
    id ck_src_host_iface = find_interface(ck_src_host_proto, kCkSrcHostCands, 2);
    id ck_src_vendor_iface = find_interface(ck_src_vendor_proto, kCkSrcVendorCands, 2);
    start_nsxpc_service(@"com.apple.callkit.callsourcehost",
                        ck_src_host_iface, ck_source_server, ck_src_vendor_iface, kTrackCKProvider);

    IDroidCallKitControllerServer* ck_ctrl_server = [IDroidCallKitControllerServer new];
    Protocol* ck_ctrl_host_proto = NSProtocolFromString(@"CXCallControllerHostProtocol");
    Protocol* ck_ctrl_vendor_proto = NSProtocolFromString(@"CXCallControllerVendorProtocol");
    ck_ctrl_server.serverProtocol = ck_ctrl_host_proto;
    static const char* const kCkCtrlHostCands[] = {
      "NSXPCInterface", "cx_callControllerHostInterface",
    };
    static const char* const kCkCtrlVendorCands[] = {
      "NSXPCInterface", "cx_callControllerVendorInterface",
    };
    id ck_ctrl_host_iface = find_interface(ck_ctrl_host_proto, kCkCtrlHostCands, 2);
    id ck_ctrl_vendor_iface = find_interface(ck_ctrl_vendor_proto, kCkCtrlVendorCands, 2);
    start_nsxpc_service(@"com.apple.callkit.callcontrollerhost",
                        ck_ctrl_host_iface, ck_ctrl_server, ck_ctrl_vendor_iface, kTrackCKController);

    IDroidVoIPServer* voip_server = [IDroidVoIPServer new];
    Protocol* voip_host_proto = NSProtocolFromString(@"PKVoIPXPCServer");
    Protocol* voip_client_proto = NSProtocolFromString(@"PKVoIPXPCClient");
    voip_server.serverProtocol = voip_host_proto;
    id voip_host_iface = find_interface(voip_host_proto, NULL, 0);
    id voip_client_iface = find_interface(voip_client_proto, NULL, 0);
    start_nsxpc_service(@"com.apple.telephonyutilities.callservicesdaemon.voip",
                        voip_host_iface, voip_server, voip_client_iface, kTrackNone);

    pthread_t state_tid;
    int err = pthread_create(&state_tid, NULL, call_state_thread, NULL);
    if (err == 0) pthread_detach(state_tid);
    else audit_log("cannot start state reader thread: errno=%d", err);

    dispatch_main();
  }
  return 0;
}
