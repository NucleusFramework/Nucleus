@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.desktop.application.dsl

import java.io.Serializable

/** One polkit action: the text its agent shows and who may perform it. */
public class PolkitActionDefinition(
    /** The action id, also the `.policy` file name. */
    public val id: String,
) : Serializable {
    /** The dialog text (`<message>`), on one line. Required. */
    public var message: String? = null

    /** What `pkaction` lists (`<description>`); [message] when `null`. */
    public var description: String? = null

    /** Subjects in an active local session. Defaults to the user's own password. */
    public var allowActive: PolkitAuthorization = PolkitAuthorization.AuthSelf

    /** Subjects in an inactive local session. */
    public var allowInactive: PolkitAuthorization = PolkitAuthorization.No

    /** Any other subject, remote sessions included. */
    public var allowAny: PolkitAuthorization = PolkitAuthorization.No

    /** Serialization constants. */
    public companion object {
        private const val serialVersionUID = 1L
    }
}

/** What polkit answers for a subject, a `<defaults>` value of a `.policy` action. */
public enum class PolkitAuthorization(
    public val value: String,
) {
    /** Always denied, without a prompt. */
    No("no"),

    /** Always granted, without a prompt. */
    Yes("yes"),

    /** The user's own password. */
    AuthSelf("auth_self"),

    /** The user's own password, remembered for a few minutes. */
    AuthSelfKeep("auth_self_keep"),

    /** An administrator's password. */
    AuthAdmin("auth_admin"),

    /** An administrator's password, remembered for a few minutes. */
    AuthAdminKeep("auth_admin_keep"),
}
