// Copyright 2026 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "base/android/callback_android.h"
#include "base/files/file_path.h"
#include "base/functional/callback.h"
#include "chrome/browser/browser_process.h"
#include "chrome/browser/profiles/profile.h"
#include "chrome/browser/profiles/profile_manager.h"
#include "chrome/browser/profiles/profiles_state.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "chrome/browser/profiles/android/jni_headers/LockedProfile_jni.h"

namespace {

// Directory of Saulium's locked profile, inside the user data directory.
constexpr char kLockedProfileDir[] = "Locked";

base::FilePath GetLockedProfilePath() {
  return g_browser_process->profile_manager()->user_data_dir().AppendASCII(
      kLockedProfileDir);
}

}  // namespace

static void JNI_LockedProfile_Load(
    base::OnceCallback<void(Profile*)> callback) {
  // A second regular profile on Android needs StartupData to hand its
  // pre-created objects to the startup profile only.
  if (!profiles::IsAndroidMultiprofileStartupDataEnabled()) {
    std::move(callback).Run(nullptr);
    return;
  }
  g_browser_process->profile_manager()->CreateProfileAsync(
      GetLockedProfilePath(), std::move(callback));
}

static bool JNI_LockedProfile_IsLockedProfile(Profile* profile) {
  return profile->GetOriginalProfile()->GetPath() == GetLockedProfilePath();
}

DEFINE_JNI(LockedProfile)
