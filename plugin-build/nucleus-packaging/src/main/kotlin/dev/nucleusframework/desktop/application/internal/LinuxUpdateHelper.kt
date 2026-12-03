/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import java.io.File

/**
 * Passwordless, signature-verified self-update for signed Linux DEB/RPM installs (issue #158),
 * plus shared Linux `after-install` / `after-remove` maintainer script composition.
 *
 * Install model (single source of truth):
 * - **Package payload** ships [HELPER_FILE_NAME] next to the launcher and
 *   [PUBLIC_KEY_RELATIVE_PATH] under the app dir. Those paths must be package-owned so
 *   `dpkg -S` / `rpm -qf` can attribute the helper to this app.
 * - **afterInstall** only hardens permissions and installs a polkit policy scoped to that
 *   helper path (`allow_active=yes`). It must not rewrite the helper.
 * - **afterRemove** deletes that polkit policy on uninstall (not on an upgrade).
 */
@Suppress("MaxLineLength") // Embedded bash script templates use long readable command lines.
public object LinuxUpdateHelper {
    public const val HELPER_FILE_NAME: String = "nucleus-update-helper"
    public const val PUBLIC_KEY_RELATIVE_PATH: String = "resources/nucleus-update.pub.asc"

    /**
     * Standard electron-builder Linux `afterInstall` body (alternatives symlink, chrome-sandbox
     * permissions, mime/desktop database refresh, Ubuntu 24+ AppArmor profile installation).
     */
    public val BASE_AFTER_INSTALL_SCRIPT: String =
        $$"""
        #!/bin/bash

        if type update-alternatives >/dev/null 2>&1; then
            # Remove previous link if it doesn't use update-alternatives
            if [ -L '/usr/bin/${executable}' -a -e '/usr/bin/${executable}' -a "`readlink '/usr/bin/${executable}'`" != '/etc/alternatives/${executable}' ]; then
                rm -f '/usr/bin/${executable}'
            fi
            update-alternatives --install '/usr/bin/${executable}' '${executable}' '/opt/${sanitizedProductName}/${executable}' 100 || ln -sf '/opt/${sanitizedProductName}/${executable}' '/usr/bin/${executable}'
        else
            ln -sf '/opt/${sanitizedProductName}/${executable}' '/usr/bin/${executable}'
        fi

        SANDBOX_PATH='/opt/${sanitizedProductName}/chrome-sandbox'
        if [ -e "$SANDBOX_PATH" ]; then
            # Check if user namespaces are supported by the kernel and working with a quick test:
            if ! { [[ -L /proc/self/ns/user ]] && unshare --user true; }; then
                # Use SUID chrome-sandbox only on systems without user namespaces:
                chmod 4755 "$SANDBOX_PATH" || true
            else
                chmod 0755 "$SANDBOX_PATH" || true
            fi
        fi

        if hash update-mime-database 2>/dev/null; then
            update-mime-database /usr/share/mime || true
        fi

        if hash update-desktop-database 2>/dev/null; then
            update-desktop-database /usr/share/applications || true
        fi

        # Install apparmor profile. (Ubuntu 24+)
        # First check if the version of AppArmor running on the device supports our profile.
        # This is in order to keep backwards compatibility with Ubuntu 22.04 which does not support abi/4.0.
        # In that case, we just skip installing the profile since the app runs fine without it on 22.04.
        #
        # Those apparmor_parser flags are akin to performing a dry run of loading a profile.
        # https://wiki.debian.org/AppArmor/HowToUse#Dumping_profiles
        #
        # Unfortunately, at the moment AppArmor doesn't have a good story for backwards compatibility.
        # https://askubuntu.com/questions/1517272/writing-a-backwards-compatible-apparmor-profile
        if apparmor_status --enabled > /dev/null 2>&1; then
          APPARMOR_PROFILE_SOURCE='/opt/${sanitizedProductName}/resources/apparmor-profile'
          APPARMOR_PROFILE_TARGET='/etc/apparmor.d/${executable}'
          if apparmor_parser --skip-kernel-load --debug "$APPARMOR_PROFILE_SOURCE" > /dev/null 2>&1; then
            cp -f "$APPARMOR_PROFILE_SOURCE" "$APPARMOR_PROFILE_TARGET"

            # Updating the current AppArmor profile is not possible and probably not meaningful in a chroot'ed environment.
            # Use cases are for example environments where images for clients are maintained.
            # There, AppArmor might correctly be installed, but live updating makes no sense.
            if ! { [ -x '/usr/bin/ischroot' ] && /usr/bin/ischroot; } && hash apparmor_parser 2>/dev/null; then
              # Extra flags taken from dh_apparmor:
              # > By using '-W -T' we ensure that any abstraction updates are also pulled in.
              # https://wiki.debian.org/AppArmor/Contribute/FirstTimeProfileImport
              apparmor_parser --replace --write-cache --skip-read-cache "$APPARMOR_PROFILE_TARGET"
            fi
          else
            echo "Skipping the installation of the AppArmor profile as this version of AppArmor does not seem to support the bundled profile"
          fi
        fi
        """.trimIndent() + "\n"

    /**
     * Self-contained bash helper: copy the caller-supplied package and signature into a
     * root-owned working directory, verify the detached signature of that copy against the
     * bundled public key, ensure the package upgrades only the app that owns this helper and is
     * not a downgrade, then `dpkg -i` / `rpm -U` the verified copy.
     */
    public val SCRIPT: String =
        $$"""
        #!/usr/bin/env bash
        # Installed by Nucleus as a package-owned file. Verifies a signed update against the
        # bundled public key and, if valid, for this same app and a strict upgrade, installs it.
        # Invoked via pkexec (see polkit policy installed by afterInstall).
        set -eu
        if [ "$#" -lt 1 ]; then echo "usage: nucleus-update-helper <package>" >&2; exit 2; fi
        SRC_PKG="$1"
        [ -f "$SRC_PKG" ] || { echo "package not found: $SRC_PKG" >&2; exit 2; }
        SRC_SIG="$SRC_PKG.asc"
        [ -f "$SRC_SIG" ] || { echo "missing signature: $SRC_SIG" >&2; exit 4; }
        SELF="$(readlink -f "$0")"
        APPDIR="$(dirname "$SELF")"
        PUBKEY="$APPDIR/resources/nucleus-update.pub.asc"
        [ -f "$PUBKEY" ] || { echo "missing public key: $PUBKEY" >&2; exit 4; }

        # Copy into a root-owned working dir BEFORE verifying, then verify and install the copies.
        # The source path is writable by the unprivileged caller, so verifying it and re-opening it
        # for install would let the bytes be swapped in between (TOCTOU); the root-owned copy cannot.
        WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT; chmod 700 "$WORK"
        PKG="$WORK/$(basename "$SRC_PKG")"
        SIG="$PKG.asc"
        cp -- "$SRC_PKG" "$PKG"
        cp -- "$SRC_SIG" "$SIG"

        # Verify the detached signature of the copy against the bundled key in a throwaway keyring.
        # gpgv never starts a gpg-agent; gpg --import/--verify would daemonize one for this homedir
        # and, having no idle timeout, it would keep the app's systemd scope alive forever (#567).
        # gpg --dearmor is a pure filter: no keyring or agent access.
        KR="$WORK/keyring"; mkdir -p "$KR"; chmod 700 "$KR"
        gpg --homedir "$KR" --batch --quiet --dearmor < "$PUBKEY" > "$KR/pub.gpg"
        gpgv --keyring "$KR/pub.gpg" "$SIG" "$PKG"

        # Only upgrade THIS app: new package name must match the package that owns the helper.
        # The helper is shipped in the package payload so package managers track this path.
        case "$PKG" in
          *.deb)
            OWNER="$(dpkg -S "$SELF" 2>/dev/null | cut -d: -f1 | head -n1)"
            NEW="$(dpkg-deb -f "$PKG" Package)"
            [ -n "$OWNER" ] && [ "$NEW" = "$OWNER" ] || { echo "package mismatch: $NEW != $OWNER" >&2; exit 3; }
            # Refuse downgrades: dpkg -i does not, so a signed older release could roll the app back.
            CUR="$(dpkg-query -W -f='${Version}' "$OWNER" 2>/dev/null || true)"
            NEWVER="$(dpkg-deb -f "$PKG" Version)"
            if [ -n "$CUR" ] && ! dpkg --compare-versions "$NEWVER" gt "$CUR"; then
              echo "refusing non-upgrade: $NEWVER is not newer than installed $CUR" >&2; exit 5
            fi
            # Not exec: the EXIT trap must still run to remove the root-owned work dir (#567).
            dpkg -i "$PKG"
            ;;
          *.rpm)
            OWNER="$(rpm -qf --qf '%{NAME}' "$SELF" 2>/dev/null || true)"
            NEW="$(rpm -qp --qf '%{NAME}' "$PKG")"
            [ -n "$OWNER" ] && [ "$NEW" = "$OWNER" ] || { echo "package mismatch: $NEW != $OWNER" >&2; exit 3; }
            # rpm -U (without --oldpackage) already refuses downgrades.
            # Not exec: the EXIT trap must still run to remove the root-owned work dir (#567).
            rpm -U "$PKG"
            ;;
          *) echo "unsupported package: $PKG" >&2; exit 2 ;;
        esac
        """.trimIndent()

    /** Writes the package-owned helper next to the launcher inside the app image. */
    public fun writeHelper(appDir: File) {
        val helper = appDir.resolve(HELPER_FILE_NAME)
        helper.writeText(SCRIPT + "\n")
        helper.setExecutable(true)
    }

    /**
     * afterInstall fragment: harden the **already packaged** helper and install a polkit policy
     * that lets an active local session run only that path without a password.
     */
    public fun polkitAfterInstallFragment(): String =
        $$"""

        # --- Nucleus passwordless self-update (signature-verified) ---
        # Helper + public key are package payload files (see LinuxUpdateHelper.writeHelper).
        NUCLEUS_HELPER='/opt/${sanitizedProductName}/nucleus-update-helper'
        NUCLEUS_POLKIT_ACTION='dev.nucleusframework.${executable}.update'

        if [ -f "$NUCLEUS_HELPER" ]; then
          chmod 0755 "$NUCLEUS_HELPER"
          chown root:root "$NUCLEUS_HELPER" 2>/dev/null || true
        else
          echo "Nucleus silent update: missing $NUCLEUS_HELPER (not bundled in package)" >&2
        fi

        # polkit: an ACTIVE local session may run ONLY this helper without a password.
        POLKIT_DIR='/usr/share/polkit-1/actions'
        if mkdir -p "$POLKIT_DIR" 2>/dev/null; then
        cat > "$POLKIT_DIR/$NUCLEUS_POLKIT_ACTION.policy" <<NUCLEUS_POLKIT_EOF
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE policyconfig PUBLIC "-//freedesktop//DTD PolicyKit Policy Configuration 1.0//EN"
         "http://www.freedesktop.org/standards/PolicyKit/1/policyconfig.dtd">
        <policyconfig>
          <action id="$NUCLEUS_POLKIT_ACTION">
            <description>Install ${sanitizedProductName} updates</description>
            <message>Authentication is required to install ${sanitizedProductName} updates</message>
            <defaults>
              <allow_any>auth_admin</allow_any>
              <allow_inactive>auth_admin</allow_inactive>
              <allow_active>yes</allow_active>
            </defaults>
            <annotate key="org.freedesktop.policykit.exec.path">$NUCLEUS_HELPER</annotate>
            <annotate key="org.freedesktop.policykit.exec.allow_gui">true</annotate>
          </action>
        </policyconfig>
        NUCLEUS_POLKIT_EOF
        fi
        """.trimIndent() + "\n"

    /**
     * afterRemove fragment: drop the polkit policy installed by [polkitAfterInstallFragment].
     * Kept on an upgrade, see [LinuxPolkitActions.removeUnlessUpgrade].
     */
    public fun polkitAfterRemoveFragment(): String =
        "\n# --- Nucleus passwordless self-update cleanup ---\n" +
            LinuxPolkitActions.removeUnlessUpgrade(
                listOf(LinuxPolkitActions.policyPath($$"dev.nucleusframework.${executable}.update")),
            )

    /**
     * Concatenates [baseScript], the optional polkit helper fragment,
     * the `linux.polkitActions` policies and a user-supplied script.
     */
    public fun composeAfterInstallScript(
        baseScript: String = BASE_AFTER_INSTALL_SCRIPT,
        silentUpdate: Boolean,
        userScript: String?,
        polkitActions: List<PolkitActionDefinition> = emptyList(),
    ): String =
        buildString {
            append(baseScript.trimEnd())
            append('\n')
            if (silentUpdate) {
                append(polkitAfterInstallFragment())
            }
            append(LinuxPolkitActions.afterInstallFragment(polkitActions))
            appendUserScript(userScript)
        }

    /**
     * Builds the after-remove template. Returns `null` when there is nothing to emit
     * (silent update off, no polkit action and no user script), so electron-builder keeps
     * its default unlink behaviour.
     */
    public fun composeAfterRemoveScript(
        silentUpdate: Boolean,
        userScript: String?,
        polkitActions: List<PolkitActionDefinition> = emptyList(),
    ): String? {
        val extra = userScript?.trim().orEmpty()
        if (!silentUpdate && polkitActions.isEmpty() && extra.isEmpty()) return null
        return buildString {
            append("#!/bin/bash\n")
            if (silentUpdate) {
                append(polkitAfterRemoveFragment())
            }
            append(LinuxPolkitActions.afterRemoveFragment(polkitActions))
            appendUserScript(userScript)
        }
    }

    private fun StringBuilder.appendUserScript(userScript: String?) {
        val extra = userScript?.trim().orEmpty()
        if (extra.isEmpty()) return
        append('\n')
        append(extra)
        if (!extra.endsWith('\n')) append('\n')
    }
}
