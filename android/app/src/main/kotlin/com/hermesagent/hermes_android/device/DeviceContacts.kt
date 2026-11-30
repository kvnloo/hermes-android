package com.hermesagent.hermes_android.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds
import androidx.core.content.ContextCompat

/**
 * Contact search through ContactsContract. Search only: there is no operation that lists
 * the address book. Only the detail categories the user shared ([fields]) leave the phone.
 */
internal class DeviceContacts(private val context: Context) {
    fun search(arguments: Map<*, *>, sharedFields: List<String>): Map<String, Any?> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            throw DeviceFailure.unavailable("permission_denied", "Contacts access is not allowed. Allow Contacts for z0 Agent in Android Settings.", "app")
        }
        val query = (arguments["query"] as? String)?.trim()
        if (query.isNullOrEmpty() || query.length > 200) {
            throw DeviceFailure.invalid("A contacts search needs a non-empty name, email address, or phone number")
        }
        val limit = ((arguments["limit"] as? Number)?.toInt() ?: 5).coerceIn(1, 10)
        val fields = arguments.stringList("fields") ?: sharedFields
        if (!sharedFields.containsAll(fields)) {
            throw DeviceFailure.unavailable("not_shared", "One or more contact details are not shared with this agent.")
        }
        val ids = LinkedHashSet<Long>()
        fun collect(uri: Uri, column: String) {
            context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                while (c.moveToNext() && ids.size < limit) ids += c.getLong(0)
            }
        }
        val encoded = Uri.encode(query)
        collect(Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, encoded), ContactsContract.Contacts._ID)
        if (ids.size < limit && query.contains('@')) {
            collect(Uri.withAppendedPath(CommonDataKinds.Email.CONTENT_FILTER_URI, encoded), CommonDataKinds.Email.CONTACT_ID)
        }
        if (ids.size < limit && query.count { it.isDigit() } >= 3) {
            collect(Uri.withAppendedPath(CommonDataKinds.Phone.CONTENT_FILTER_URI, encoded), CommonDataKinds.Phone.CONTACT_ID)
        }
        return mapOf("contacts" to ids.map { contact(it, fields) }, "fields" to fields)
    }

    private fun contact(id: Long, fields: List<String>): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>("id" to id.toString())
        val phones = mutableListOf<Map<String, String?>>()
        val emails = mutableListOf<Map<String, String?>>()
        val addresses = mutableListOf<Map<String, String?>>()
        var birthday: String? = null
        val projection = arrayOf(
            ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA2,
            ContactsContract.Data.DATA3, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
        )
        context.contentResolver.query(ContactsContract.Data.CONTENT_URI, projection,
            "${ContactsContract.Data.CONTACT_ID}=?", arrayOf(id.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                if (out["name"] == null) out["name"] = c.getString(4)
                val kind = c.getString(0)
                val value = c.getString(1) ?: continue
                val type = c.getInt(2)
                val custom = c.getString(3)
                when (kind) {
                    CommonDataKinds.Phone.CONTENT_ITEM_TYPE -> if ("phone" in fields) phones += mapOf(
                        "value" to value, "label" to CommonDataKinds.Phone.getTypeLabel(context.resources, type, custom).toString())
                    CommonDataKinds.Email.CONTENT_ITEM_TYPE -> if ("email" in fields) emails += mapOf(
                        "value" to value, "label" to CommonDataKinds.Email.getTypeLabel(context.resources, type, custom).toString())
                    CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE -> if ("address" in fields) addresses += mapOf(
                        "value" to value, "label" to CommonDataKinds.StructuredPostal.getTypeLabel(context.resources, type, custom).toString())
                    CommonDataKinds.Event.CONTENT_ITEM_TYPE ->
                        if ("birthday" in fields && type == CommonDataKinds.Event.TYPE_BIRTHDAY) birthday = value
                }
            }
        }
        if ("phone" in fields) out["phones"] = phones.distinctBy { it["value"] }
        if ("email" in fields) out["emails"] = emails.distinctBy { it["value"] }
        if ("address" in fields) out["addresses"] = addresses.distinctBy { it["value"] }
        if ("birthday" in fields) out["birthday"] = birthday
        return out
    }
}
