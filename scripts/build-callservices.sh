#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the CallKit / callservicesd NSXPC adapter (guest/callservices, arm64e, iOS SDK)
# into build/guest-callservices/idroid-callservices, ad hoc signed with its entitlements.
set -eu
cd "$(dirname "$0")/.."
O=build/guest-callservices
mkdir -p "$O"
T="$O/idroid-callservices.new"
rm -f "$T"
trap 'rm -f "$T"' EXIT
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc \
  -framework Foundation guest/callservices/idroid-callservices.m -o "$T"
codesign -f -s - --entitlements guest/callservices/entitlements.plist "$T"
mv "$T" "$O/idroid-callservices"
ls -l "$O/idroid-callservices"
