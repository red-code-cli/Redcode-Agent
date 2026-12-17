package ai.opencode.feature.voice.phonecontrol

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.net.URLEncoder
import java.time.Instant

@Serializable
data class ContactRecord(
    val id: String,
    val name: String,
    val phones: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
)

@Serializable
data class SmsRecord(
    val id: String,
    val address: String,
    val body: String,
    val dateIso: String,
    val isUnread: Boolean,
    val isIncoming: Boolean,
    val detectedOtp: String? = null,
)

@Serializable
data class CallLogRecord(
    val number: String,
    val cachedName: String,
    val type: String,
    val durationSeconds: Long,
    val dateIso: String,
)

/**
 * Handles Telephony (make/answer/end/speaker/mute calls, call log),
 * SMS (read/send/OTP extract), Contacts CRUD, and messaging apps (WhatsApp, Telegram, Gmail).
 */
class PhoneControlCallSmsEngine(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val permissionsProvider: () -> PhoneControlPermissionBridge = { dependency(PhoneControlPermissionBridge) },
) {
    private val context: Context get() = contextProvider()

    suspend fun makeCall(target: String, confirmContactLookup: Boolean = true): Map<String, String> {
        val number = resolveNumber(target, confirmContactLookup)
            ?: return mapOf("status" to "not_found", "message" to "No phone number found for '$target'.")
        val hasCall = permissionsProvider().ensureRequirement(PhonePermissionRequirement.PhoneCalls)
        val uri = "tel:${Uri.encode(number)}".toUri()
        val intent = Intent(if (hasCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = launchIntent(intent)
        return if (launched) {
            mapOf(
                "status" to if (hasCall) "calling" else "dialer_opened",
                "target" to target,
                "number" to number,
            )
        } else {
            mapOf("status" to "error", "message" to "No dialer app handled call for $number.")
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun answerCall(): Map<String, String> {
        val hasPerm = permissionsProvider().ensureRequirement(PhonePermissionRequirement.PhoneCalls)
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (hasPerm && telecom != null) {
            val ok = runCatching {
                @Suppress("DEPRECATION")
                telecom.acceptRingingCall()
                true
            }.getOrDefault(false)
            if (ok) return mapOf("status" to "answered")
        }
        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null) {
            for (term in listOf("Answer", "Accept", "Pick up")) {
                if (a11y.tap(query = term)) return mapOf("status" to "answered_via_accessibility")
            }
        }
        return mapOf("status" to "failed", "message" to "Could not answer incoming call; check Phone permission.")
    }

    @SuppressLint("MissingPermission")
    suspend fun endCall(): Map<String, String> {
        val hasPerm = permissionsProvider().ensureRequirement(PhonePermissionRequirement.PhoneCalls)
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (hasPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && telecom != null) {
            val ended = runCatching {
                @Suppress("DEPRECATION")
                telecom.endCall()
            }.getOrDefault(false)
            if (ended) return mapOf("status" to "ended")
        }
        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null) {
            for (term in listOf("End call", "End", "Decline", "Hang up")) {
                if (a11y.tap(query = term)) return mapOf("status" to "ended_via_accessibility")
            }
        }
        return mapOf("status" to "failed", "message" to "Could not end active call; check Phone permission or Accessibility.")
    }

    suspend fun setCallAudio(speakerOn: Boolean? = null, muteMic: Boolean? = null): Map<String, String> {
        val audioManager = context.getSystemService(AudioManager::class.java)
            ?: return mapOf("status" to "error", "message" to "AudioManager unavailable.")
        val updates = mutableMapOf<String, String>("status" to "updated")
        if (speakerOn != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (speakerOn) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                val device = runCatching {
                    audioManager.availableCommunicationDevices.firstOrNull { it.type == targetType }
                }.getOrNull()
                if (device != null) {
                    runCatching { audioManager.setCommunicationDevice(device) }
                }
            }
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = speakerOn }
            updates["speaker"] = if (speakerOn) "on" else "off"
        }
        if (muteMic != null) {
            runCatching { audioManager.isMicrophoneMute = muteMic }
            updates["muted"] = if (muteMic) "on" else "off"
        }
        return updates
    }

    suspend fun readCallLog(limit: Int = 15, filterType: String = "all"): List<CallLogRecord> = withContext(Dispatchers.IO) {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.PhoneCalls)) return@withContext emptyList()
        if (context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return@withContext emptyList()
        }
        val selection = when (filterType.lowercase()) {
            "missed" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.MISSED_TYPE}"
            "incoming" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.INCOMING_TYPE}"
            "outgoing" -> "${CallLog.Calls.TYPE} = ${CallLog.Calls.OUTGOING_TYPE}"
            else -> null
        }
        val results = mutableListOf<CallLogRecord>()
        runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DURATION,
                    CallLog.Calls.DATE,
                ),
                selection,
                null,
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                val maxRows = limit.coerceIn(1, 50)
                while (cursor.moveToNext() && results.size < maxRows) {
                    val number = cursor.getString(0).orEmpty()
                    val name = cursor.getString(1).orEmpty()
                    val typeInt = cursor.getInt(2)
                    val duration = cursor.getLong(3)
                    val dateMs = cursor.getLong(4)
                    val typeLabel = when (typeInt) {
                        CallLog.Calls.INCOMING_TYPE -> "incoming"
                        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                        CallLog.Calls.MISSED_TYPE -> "missed"
                        CallLog.Calls.REJECTED_TYPE -> "rejected"
                        else -> "other"
                    }
                    results += CallLogRecord(
                        number = number,
                        cachedName = name,
                        type = typeLabel,
                        durationSeconds = duration,
                        dateIso = Instant.ofEpochMilli(dateMs).toString(),
                    )
                }
            }
        }
        results
    }

    suspend fun readSms(limit: Int = 15, unreadOnly: Boolean = false, senderFilter: String? = null): List<SmsRecord> =
        withContext(Dispatchers.IO) {
            if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.Sms)) return@withContext emptyList()
            if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
                return@withContext emptyList()
            }
            val list = mutableListOf<SmsRecord>()
            val selection = if (unreadOnly) "${Telephony.Sms.READ} = 0" else null
            runCatching {
                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(
                        Telephony.Sms._ID,
                        Telephony.Sms.ADDRESS,
                        Telephony.Sms.BODY,
                        Telephony.Sms.DATE,
                        Telephony.Sms.READ,
                        Telephony.Sms.TYPE,
                    ),
                    selection,
                    null,
                    "${Telephony.Sms.DATE} DESC",
                )?.use { cursor ->
                    val maxRows = limit.coerceIn(1, 50)
                    val needle = senderFilter?.trim()?.lowercase()
                    while (cursor.moveToNext() && list.size < maxRows) {
                        val address = cursor.getString(1).orEmpty()
                        val body = cursor.getString(2).orEmpty()
                        if (!needle.isNullOrEmpty() && !address.lowercase().contains(needle) && !body.lowercase().contains(needle)) {
                            continue
                        }
                        val dateMs = cursor.getLong(3)
                        val isRead = cursor.getInt(4) != 0
                        val msgType = cursor.getInt(5)
                        list += SmsRecord(
                            id = cursor.getString(0).orEmpty(),
                            address = address,
                            body = body.take(500),
                            dateIso = Instant.ofEpochMilli(dateMs).toString(),
                            isUnread = !isRead,
                            isIncoming = msgType == Telephony.Sms.MESSAGE_TYPE_INBOX,
                            detectedOtp = RedcodeNotificationListenerService.extractOtp(body),
                        )
                    }
                }
            }
            list
        }

    suspend fun sendSms(recipient: String, message: String): Map<String, String> {
        if (message.isBlank()) return mapOf("status" to "error", "message" to "Message text is empty.")
        val number = resolveNumber(recipient, lookup = true)
            ?: return mapOf("status" to "not_found", "message" to "No phone number found for '$recipient'.")
        val granted = permissionsProvider().ensureRequirement(PhonePermissionRequirement.Sms)
        if (granted && context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
            val sent = withContext(Dispatchers.IO) {
                runCatching {
                    val manager = context.getSystemService(SmsManager::class.java)
                        ?: @Suppress("DEPRECATION") SmsManager.getDefault()
                    val parts = manager.divideMessage(message)
                    if (parts.size > 1) {
                        manager.sendMultipartTextMessage(number, null, parts, null, null)
                    } else {
                        manager.sendTextMessage(number, null, message, null, null)
                    }
                    true
                }.getOrDefault(false)
            }
            if (sent) return mapOf("status" to "sent", "recipient" to recipient, "number" to number)
        }
        val compose = Intent(Intent.ACTION_SENDTO, "smsto:${Uri.encode(number)}".toUri()).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (launchIntent(compose)) {
            mapOf("status" to "opened_sms_composer", "number" to number)
        } else {
            mapOf("status" to "error", "message" to "Unable to send or open SMS composer.")
        }
    }

    suspend fun searchContacts(query: String): List<ContactRecord> = withContext(Dispatchers.IO) {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.Contacts)) return@withContext emptyList()
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return@withContext emptyList()
        }
        val needle = query.trim().lowercase()
        val byId = linkedMapOf<String, ContactRecord>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                ),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext() && byId.size < 40) {
                    val id = cursor.getString(0).orEmpty()
                    val name = cursor.getString(1).orEmpty()
                    val num = cursor.getString(2).orEmpty()
                    if (needle.isNotEmpty() && !name.lowercase().contains(needle) && !num.contains(needle)) continue
                    val existing = byId[id]
                    byId[id] = if (existing == null) {
                        ContactRecord(id = id, name = name, phones = listOf(num))
                    } else {
                        existing.copy(phones = (existing.phones + num).distinct())
                    }
                }
            }
        }
        byId.values.toList()
    }

    suspend fun addContact(name: String, phone: String, email: String? = null): Map<String, String> = withContext(Dispatchers.IO) {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.Contacts)) {
            return@withContext mapOf("status" to "permission_required", "permission" to "Contacts")
        }
        val ops = arrayListOf<ContentProviderOperation>()
        val rawIndex = ops.size
        ops += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
            .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
            .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
            .build()
        ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
            .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
            .build()
        if (phone.isNotBlank()) {
            ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                .build()
        }
        if (!email.isNullOrBlank()) {
            ops += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, email)
                .build()
        }
        val ok = runCatching {
            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        }.getOrDefault(false)
        if (ok) mapOf("status" to "added", "name" to name, "phone" to phone)
        else mapOf("status" to "error", "message" to "Could not save contact '$name'.")
    }

    suspend fun updateContact(queryName: String, newName: String? = null, newPhone: String? = null): Map<String, String> =
        withContext(Dispatchers.IO) {
            if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.Contacts)) {
                return@withContext mapOf("status" to "permission_required", "permission" to "Contacts")
            }
            val found = searchContacts(queryName).firstOrNull()
                ?: return@withContext mapOf("status" to "not_found", "message" to "No contact found matching '$queryName'.")
            val ops = arrayListOf<ContentProviderOperation>()
            if (!newName.isNullOrBlank()) {
                ops += ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                        "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                        arrayOf(found.id, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
                    )
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, newName)
                    .build()
            }
            if (!newPhone.isNullOrBlank()) {
                ops += ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                        "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                        arrayOf(found.id, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE),
                    )
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, newPhone)
                    .build()
            }
            if (ops.isEmpty()) return@withContext mapOf("status" to "no_changes")
            val ok = runCatching {
                context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                true
            }.getOrDefault(false)
            if (ok) mapOf("status" to "updated", "contact" to (newName ?: found.name))
            else mapOf("status" to "error", "message" to "Could not update contact '${found.name}'.")
        }

    suspend fun deleteContact(queryName: String): Map<String, String> = withContext(Dispatchers.IO) {
        if (!permissionsProvider().ensureRequirement(PhonePermissionRequirement.Contacts)) {
            return@withContext mapOf("status" to "permission_required", "permission" to "Contacts")
        }
        val found = searchContacts(queryName).firstOrNull()
            ?: return@withContext mapOf("status" to "not_found", "message" to "No contact matching '$queryName'.")
        val deleted = runCatching {
            context.contentResolver.delete(
                ContactsContract.RawContacts.CONTENT_URI,
                "${ContactsContract.RawContacts.CONTACT_ID} = ?",
                arrayOf(found.id),
            )
        }.getOrDefault(0)
        if (deleted > 0) mapOf("status" to "deleted", "name" to found.name)
        else mapOf("status" to "error", "message" to "Could not delete contact '${found.name}'.")
    }

    suspend fun openMessagingAppFlow(
        app: String,
        action: String = "open",
        recipient: String? = null,
        subject: String? = null,
        message: String? = null,
    ): Map<String, String> {
        val normalizedApp = app.trim().lowercase()
        val a11y = RedcodeAccessibilityService.instance()
        when (normalizedApp) {
            "whatsapp" -> {
                val resolvedRaw = recipient?.let { resolveNumber(it, lookup = true) }
                val number = resolvedRaw?.let { normalizeWhatsAppPhone(it) }
                if (action == "whatsapp_voice_call" || action == "whatsapp_video_call") {
                    val isVideo = action == "whatsapp_video_call"
                    return makeWhatsAppCall(recipient = recipient.orEmpty(), resolvedDigits = number, isVideo = isVideo, a11y = a11y)
                }
                val uri = if (!number.isNullOrBlank()) {
                    val encodedText = if (!message.isNullOrBlank()) "&text=${URLEncoder.encode(message, "UTF-8")}" else ""
                    "https://api.whatsapp.com/send?phone=$number$encodedText".toUri()
                } else null
                val launchRev = RedcodeAccessibilityService.currentUiRevision()
                val launched = if (uri != null) {
                    launchIntent(Intent(Intent.ACTION_VIEW, uri).setPackage("com.whatsapp")) ||
                        launchIntent(Intent(Intent.ACTION_VIEW, uri))
                } else {
                    launchPackage("com.whatsapp") || launchPackage("com.whatsapp.w4b")
                }
                if (!launched) return mapOf("status" to "not_installed", "app" to "WhatsApp")
                if (action == "send" && !message.isNullOrBlank() && a11y != null) {
                    a11y.awaitPackageForeground(listOf("com.whatsapp", "com.whatsapp.w4b"), timeoutMs = 1_600L)
                    a11y.awaitUiTransition(launchRev, maxWaitMs = 450L)
                    a11y.dismissPopupsAndAds()
                    if (number.isNullOrBlank() && !recipient.isNullOrBlank()) {
                        val searchRev = RedcodeAccessibilityService.currentUiRevision()
                        a11y.tap(query = "Search", autoScroll = false, ocrFallback = false)
                        a11y.awaitUiTransition(searchRev, maxWaitMs = 300L)
                        val typeRev = RedcodeAccessibilityService.currentUiRevision()
                        a11y.typeText(recipient)
                        a11y.awaitUiTransition(typeRev, maxWaitMs = 600L)
                        val pickRev = RedcodeAccessibilityService.currentUiRevision()
                        a11y.tap(query = recipient, autoScroll = false)
                        a11y.awaitUiTransition(pickRev, maxWaitMs = 500L)
                    }
                    // Safe fast send: explicitly blocks Voice Note/Mic button, uses viewId + IME fallback.
                    val beforeSig = a11y.screenSignature()
                    val sendRev = RedcodeAccessibilityService.currentUiRevision()
                    val tappedSend = a11y.clickWhatsAppSendFast(expectedText = message)
                    if (tappedSend) a11y.awaitUiTransition(sendRev, maxWaitMs = 320L)
                    val afterSig = a11y.screenSignature()
                    return mapOf(
                        "status" to if (tappedSend) "sent_verified" else "opened_needs_send_tap",
                        "app" to "WhatsApp",
                        "action" to action,
                        "verified" to "${tappedSend && beforeSig != afterSig}",
                    )
                }
                return mapOf("status" to "opened", "app" to "WhatsApp", "action" to action)
            }
            "telegram" -> {
                val hasHandle = !recipient.isNullOrBlank() && !recipient.contains(" ") && recipient.startsWith("@")
                val launchRev = RedcodeAccessibilityService.currentUiRevision()
                val launched = if (hasHandle) {
                    val handle = recipient.orEmpty().removePrefix("@")
                    launchIntent(Intent(Intent.ACTION_VIEW, "https://t.me/$handle".toUri()).setPackage("org.telegram.messenger")) ||
                        launchPackage("org.telegram.messenger")
                } else {
                    launchPackage("org.telegram.messenger")
                }
                if (!launched) return mapOf("status" to "not_installed", "app" to "Telegram")
                if (action == "send" && !message.isNullOrBlank() && a11y != null) {
                    a11y.awaitPackageForeground(listOf("org.telegram.messenger"), timeoutMs = 1_600L)
                    a11y.awaitUiTransition(launchRev, maxWaitMs = 450L)
                    a11y.dismissPopupsAndAds()
                    if (!hasHandle && !recipient.isNullOrBlank()) {
                        val searchRev = RedcodeAccessibilityService.currentUiRevision()
                        a11y.tap(query = "Search", autoScroll = false, ocrFallback = false)
                        a11y.awaitUiTransition(searchRev, maxWaitMs = 300L)
                        val typeRev = RedcodeAccessibilityService.currentUiRevision()
                        a11y.typeText(recipient)
                        a11y.awaitUiTransition(typeRev, maxWaitMs = 600L)
                        val pickRev = RedcodeAccessibilityService.currentUiRevision()
                        a11y.tap(query = recipient, autoScroll = false)
                        a11y.awaitUiTransition(pickRev, maxWaitMs = 500L)
                    }
                    val msgRev = RedcodeAccessibilityService.currentUiRevision()
                    a11y.typeText(message, targetQuery = "Message")
                    a11y.awaitUiTransition(msgRev, maxWaitMs = 260L)
                    val beforeSig = a11y.screenSignature()
                    val sendRev = RedcodeAccessibilityService.currentUiRevision()
                    val tappedSend = a11y.tap(query = "Send", autoScroll = false)
                    if (tappedSend) a11y.awaitUiTransition(sendRev, maxWaitMs = 320L)
                    val afterSig = a11y.screenSignature()
                    return mapOf(
                        "status" to if (tappedSend) "sent_verified" else "opened_needs_send_tap",
                        "app" to "Telegram",
                        "action" to action,
                        "verified" to "${tappedSend && beforeSig != afterSig}",
                    )
                }
                return mapOf("status" to "opened", "app" to "Telegram", "action" to action)
            }
            "gmail" -> {
                val resolvedEmail = recipient?.trim()?.let { raw ->
                    if (raw.contains("@")) raw else searchContacts(raw).firstOrNull()?.emails?.firstOrNull() ?: raw
                }
                val emailUri = if (action == "send" || !resolvedEmail.isNullOrBlank()) {
                    val target = resolvedEmail.orEmpty()
                    val sub = URLEncoder.encode(subject.orEmpty(), "UTF-8")
                    val body = URLEncoder.encode(message.orEmpty(), "UTF-8")
                    "mailto:$target?subject=$sub&body=$body".toUri()
                } else null
                val launchRev = RedcodeAccessibilityService.currentUiRevision()
                val launched = if (emailUri != null) {
                    launchIntent(Intent(Intent.ACTION_SENDTO, emailUri).setPackage("com.google.android.gm")) ||
                        launchIntent(Intent(Intent.ACTION_SENDTO, emailUri))
                } else {
                    launchPackage("com.google.android.gm")
                }
                if (!launched) return mapOf("status" to "not_installed", "app" to "Gmail")
                if (action == "send" && !resolvedEmail.isNullOrBlank() && a11y != null) {
                    a11y.awaitPackageForeground(listOf("com.google.android.gm"), timeoutMs = 1_600L)
                    a11y.awaitUiTransition(launchRev, maxWaitMs = 450L)
                    a11y.dismissPopupsAndAds()
                    val sendRev = RedcodeAccessibilityService.currentUiRevision()
                    val tappedSend = a11y.tap(query = "Send", autoScroll = false)
                    if (tappedSend) a11y.awaitUiTransition(sendRev, maxWaitMs = 320L)
                    return mapOf(
                        "status" to if (tappedSend) "sent_verified" else "composed_needs_send_tap",
                        "app" to "Gmail",
                        "recipient" to resolvedEmail,
                        "verified" to "$tappedSend",
                    )
                }
                return mapOf("status" to "opened", "app" to "Gmail", "action" to action, "recipient" to resolvedEmail.orEmpty())
            }
            else -> {
                val launched = launchPackage(app)
                return mapOf("status" to if (launched) "opened" else "not_installed", "app" to app)
            }
        }
    }

    private suspend fun makeWhatsAppCall(
        recipient: String,
        resolvedDigits: String?,
        isVideo: Boolean,
        a11y: RedcodeAccessibilityService?,
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val hasContactsPerm = permissionsProvider().ensureRequirement(PhonePermissionRequirement.Contacts)
        if (hasContactsPerm && recipient.isNotBlank()) {
            val mimeType = if (isVideo) {
                "vnd.android.cursor.item/vnd.com.whatsapp.video.call"
            } else {
                "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
            }
            val dataId = runCatching {
                context.contentResolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    arrayOf(ContactsContract.Data._ID),
                    "${ContactsContract.Data.MIMETYPE} = ? AND (${ContactsContract.Data.DISPLAY_NAME_PRIMARY} LIKE ? OR ${ContactsContract.Data.DATA1} LIKE ?)",
                    arrayOf(mimeType, "%$recipient%", "%${resolvedDigits?.takeLast(10) ?: recipient}%"),
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else null
                }
            }.getOrNull()

            if (dataId != null) {
                val callIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.withAppendedPath(ContactsContract.Data.CONTENT_URI, dataId.toString()), mimeType)
                    setPackage("com.whatsapp")
                }
                if (launchIntent(callIntent)) {
                    return@withContext mapOf(
                        "status" to "whatsapp_call_initiated",
                        "call_type" to if (isVideo) "video" else "voice",
                        "recipient" to recipient,
                    )
                }
            }
        }

        // Fallback: open WhatsApp chat via phone link or search, then tap voice/video call icon
        val launchRev = RedcodeAccessibilityService.currentUiRevision()
        val opened = if (!resolvedDigits.isNullOrBlank()) {
            val uri = "https://api.whatsapp.com/send?phone=$resolvedDigits".toUri()
            launchIntent(Intent(Intent.ACTION_VIEW, uri).setPackage("com.whatsapp")) || launchIntent(Intent(Intent.ACTION_VIEW, uri))
        } else {
            launchPackage("com.whatsapp") || launchPackage("com.whatsapp.w4b")
        }
        if (!opened) return@withContext mapOf("status" to "not_installed", "app" to "WhatsApp")
        if (a11y != null) {
            a11y.awaitPackageForeground(listOf("com.whatsapp", "com.whatsapp.w4b"), timeoutMs = 1_600L)
            a11y.awaitUiTransition(launchRev, maxWaitMs = 450L)
            if (resolvedDigits.isNullOrBlank() && recipient.isNotBlank()) {
                val sRev = RedcodeAccessibilityService.currentUiRevision()
                a11y.tap(query = "Search", autoScroll = false, ocrFallback = false)
                a11y.awaitUiTransition(sRev, maxWaitMs = 300L)
                val tRev = RedcodeAccessibilityService.currentUiRevision()
                a11y.typeText(recipient)
                a11y.awaitUiTransition(tRev, maxWaitMs = 550L)
                val pRev = RedcodeAccessibilityService.currentUiRevision()
                a11y.tap(query = recipient, autoScroll = false)
                a11y.awaitUiTransition(pRev, maxWaitMs = 500L)
            }
            val tapped = a11y.tapWhatsAppCallFast(isVideo = isVideo)
            if (tapped) {
                return@withContext mapOf(
                    "status" to "whatsapp_call_initiated",
                    "call_type" to if (isVideo) "video" else "voice",
                    "recipient" to recipient,
                )
            }
        }
        mapOf("status" to "opened_chat_needs_call_tap", "app" to "WhatsApp", "recipient" to recipient)
    }

    private suspend fun resolveNumber(target: String, lookup: Boolean): String? {
        val cleaned = target.trim()
        if (cleaned.isEmpty()) return null
        val digitsOnly = cleaned.filter { it.isDigit() || it == '+' }
        if (digitsOnly.length >= 3 && cleaned.none { it.isLetter() }) return digitsOnly
        if (!lookup) return null
        return searchContacts(cleaned).firstOrNull()?.phones?.firstOrNull()
    }

    companion object {
        /**
         * Normalizes Indian and international phone strings to pure country-prefixed digits
         * suitable for WhatsApp deep links (`api.whatsapp.com/send?phone=...`).
         */
        fun normalizeWhatsAppPhone(raw: String): String? {
            val digits = raw.filter { it.isDigit() }
            if (digits.length < 7) return null
            return when {
                digits.length == 10 -> "91$digits"
                digits.length == 11 && digits.startsWith("0") -> "91${digits.drop(1)}"
                else -> digits
            }
        }
    }

    private fun launchPackage(packageName: String): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return launchIntent(launch)
    }

    private fun launchIntent(intent: Intent): Boolean {
        val a11y = RedcodeAccessibilityService.instance()
        if (a11y != null && a11y.launchIntentSafely(intent)) return true
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }
}
