// Copyright 2026 The Ultimatum Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include <memory>
#include <optional>
#include <utility>

#include "base/android/jni_string.h"
#include "base/files/file_path.h"
#include "base/files/file_util.h"
#include "base/functional/bind.h"
#include "base/memory/weak_ptr.h"
#include "base/task/thread_pool.h"
#include "chrome/browser/extensions/extension_install_prompt.h"
#include "chrome/browser/profiles/profile.h"
#include "chrome/browser/ui/android/tab_model/tab_model.h"
#include "chrome/browser/ui/android/tab_model/tab_model_list.h"
#include "content/public/browser/web_contents.h"
#include "extensions/browser/crx_installer.h"
#include "extensions/browser/install/crx_install_error.h"
#include "extensions/browser/install_prompt_data.h"

// Must come after all headers that specialize FromJniType() / ToJniType().
#include "chrome/browser/ui/android/extensions/jni_headers/ExtensionInstallFromFileBridge_jni.h"

namespace extensions {

namespace {

// The storage picker returns a content:// document URI, which CrxInstaller
// cannot open: it needs a file it can read by path. Copy the .crx into a
// scratch directory under app-private storage and install from the copy.
// Returns nullopt if the source could not be read. Runs on a blocking thread.
std::optional<base::FilePath> CopyCrxToPrivateStorage(
    const base::FilePath& source) {
  base::FilePath scratch_dir;
  if (!base::CreateNewTempDirectory(FILE_PATH_LITERAL("crx_install"),
                                    &scratch_dir)) {
    return std::nullopt;
  }

  // Keep the .crx extension: the unpacker keys some of its handling off it.
  const base::FilePath destination =
      scratch_dir.Append(FILE_PATH_LITERAL("extension.crx"));
  if (!base::CopyFile(source, destination)) {
    base::DeletePathRecursively(scratch_dir);
    return std::nullopt;
  }
  return destination;
}

void DeleteScratchDir(const base::FilePath& scratch_dir) {
  if (scratch_dir.empty()) {
    return;
  }
  base::ThreadPool::PostTask(
      FROM_HERE, {base::MayBlock(), base::TaskShutdownBehavior::BLOCK_SHUTDOWN},
      base::GetDeletePathRecursivelyCallback(scratch_dir));
}

void OnInstallComplete(const base::FilePath& scratch_dir,
                       const std::optional<CrxInstallError>& error) {
  // Drop our copy of the .crx whether or not the install worked. The user
  // already sees the outcome: either the extension appears, or CrxInstaller
  // reports the failure through its own UI.
  DeleteScratchDir(scratch_dir);
}

void InstallCopiedCrx(base::WeakPtr<content::WebContents> web_contents,
                      std::optional<base::FilePath> crx_path) {
  if (!crx_path) {
    return;
  }
  // The prompt is shown over a tab, so without one there is nothing to ask in
  // and the installer would wait forever for an answer.
  if (!web_contents) {
    DeleteScratchDir(crx_path->DirName());
    return;
  }

  // Prompt rather than installing silently: a silent install grants no
  // permissions, so the extension would arrive disabled for a permissions
  // increase and the user would have to go and enable it by hand.
  scoped_refptr<CrxInstaller> installer(CrxInstaller::Create(
      web_contents->GetBrowserContext(),
      std::make_unique<ExtensionInstallPrompt>(
          web_contents.get(), std::make_unique<InstallPromptData>(
                                  InstallPromptData::UNSET_PROMPT_TYPE))));
  installer->set_error_on_unsupported_requirements(true);
  installer->AddInstallerCallback(
      base::BindOnce(&OnInstallComplete, crx_path->DirName()));
  installer->InstallCrx(*crx_path);
}

}  // namespace

static void JNI_ExtensionInstallFromFileBridge_InstallFromContentUri(
    JNIEnv* env,
    Profile* profile,
    const std::string& content_uri) {
  if (content_uri.empty()) {
    return;
  }

  // Settings runs in its own activity with no tab of its own, so borrow the
  // active tab to host the confirmation prompt. This mirrors what a .crx
  // downloaded from a website does.
  content::WebContents* web_contents = nullptr;
  for (TabModel* model : TabModelList::models()) {
    if (model->IsActiveModel()) {
      web_contents = model->GetActiveWebContents();
      break;
    }
  }
  if (!web_contents) {
    return;
  }

  base::ThreadPool::PostTaskAndReplyWithResult(
      FROM_HERE, {base::MayBlock(), base::TaskPriority::USER_VISIBLE},
      base::BindOnce(&CopyCrxToPrivateStorage, base::FilePath(content_uri)),
      base::BindOnce(&InstallCopiedCrx, web_contents->GetWeakPtr()));
}

}  // namespace extensions

DEFINE_JNI(ExtensionInstallFromFileBridge)
