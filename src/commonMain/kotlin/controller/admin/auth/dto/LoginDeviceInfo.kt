package controller.admin.auth.dto

import kotlinx.serialization.Serializable

/**
 * Device info carried by member login / register requests (the account module's password, SMS, username,
 * social and register endpoints share this one shape). The access/refresh JWT claims are bound to
 * [deviceId]; refresh must present the same id (prevents cross-device token reuse).
 *
 * Device-id contract: [deviceId] is a random RFC 4122 UUID v4 in lowercase hyphenated form, generated once
 * by the client from a secure random source and persisted (Web localStorage / App key store). The account
 * module rejects a missing or non-conforming id (`DEVICE_ID_REQUIRED` / `INVALID_DEVICE_ID`, see
 * `AccountDeviceId`) and never generates one. The other fields are client-reported and informational.
 * Admin back-office login does not bind a device and ignores this object.
 */
@Serializable
data class LoginDeviceInfo(
    /** Client-generated, persisted UUID v4 (see the contract above); required by the account module, never minted by the server. */
    val deviceId: String? = null,
    /** 端类型：android / ios / web / desktop_mac / ...（→ server `app_id`）。 */
    val platform: String? = null,
    val deviceName: String? = null,
    val deviceModel: String? = null,
    val osVersion: String? = null,
    val appVersion: String? = null,
    val ipAddress: String? = null,
)
