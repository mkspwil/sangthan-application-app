package org.vaishnav.samiti

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Sanstha ki fixed settings. */
object Cfg {
    /** 25-12-2026 16:18 ko bank shesh ₹36,773.67 tha. Isse pehle ki sab entry is shesh me shamil hain. */
    const val OPENING_BAL = 36773.67
    const val OPENING_REF = "672029477806"
    const val OPENING_TS_FALLBACK = 1798195680000L

    /** Har receipt ki copy in dono ko jati hai */
    const val TREASURER = "7599166555"
    const val PRESIDENT = "9413146277"
    val COPY_TO: List<Pair<String, String>> = listOf(
        "अध्यक्ष श्री प्रमोद वैष्णव" to PRESIDENT,
        "कोषाध्यक्ष" to TREASURER
    )

    /** Pehli receipt ka number */
    const val FIRST_RECEIPT = 63

    /** Naya hisab shuru karne par save hua prarambhik shesh (nahi to 36356.67). */
    fun openingBal(db: Db): Double =
        db.prefs.getString("ob", null)?.toDoubleOrNull() ?: OPENING_BAL

    /** Opening ka time. Isse pehle/barabar ki entries balance me nahi jodi jaati. */
    fun openingTs(db: Db): Long {
        val saved = db.prefs.getLong("ots", 0L)
        if (saved > 0) return saved
        return OPENING_TS_FALLBACK
    }

    /** Purana hisab band karke naya prarambhik shesh tay karna. */
    fun resetBooks(db: Db, bal: Double, ts: Long) {
        db.prefs.edit().putString("ob", bal.toString()).putLong("ots", ts).apply()
    }

    /** Sabse bade number se agla (koi receipt delete ho jaye to bhi number dobara nahi aata). */
    fun nextReceiptNo(db: Db): String =
        String.format(Locale.US, "%05d", maxOf(FIRST_RECEIPT - 1, db.maxReceipt()) + 1)

    fun payMode(t: Txn): String = when {
        t.mode == "cheque" -> "चेक" + (if (t.note.isNotEmpty()) " (${t.note})" else "")
        t.mode.startsWith("phonepe") -> "UPI"
        else -> "बैंक खाता / UPI"
    }

    fun refLabel(t: Txn): String = if (t.mode == "cheque") "चेक नं." else "ट्रांजैक्शन नं."
}

/** Bank SMS (account 9476) se amount, credit/debit, reference, tarikh aur balance nikalta hai. */
object Parser {
    data class P(val type: String, val amount: Double, val ref: String, val ts: Long?, val bal: Double)

    private val amtRe = Regex("(?:Rs\\.?|INR|₹)\\s*:?\\s*([0-9,]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)
    private val refRe = Regex(
        "(?:ref(?:erence)?\\s*(?:no\\.?|number|id)?|utr|rrn|txn\\s*id)\\s*[:\\-]?\\s*([A-Za-z0-9]{6,})",
        RegexOption.IGNORE_CASE
    )
    private val dtRe = Regex("(\\d{2}-\\d{2}-\\d{4})\\s*(\\d{2}:\\d{2}:\\d{2})")
    private val balRe = Regex(
        "AVL\\s*BAL(?:ANCE)?\\s*(?:Rs\\.?|INR|₹)?\\s*:?\\s*([0-9,]+(?:\\.[0-9]+)?)",
        RegexOption.IGNORE_CASE
    )

    fun parse(body: String): P? {
        if (!body.contains("9476")) return null
        val low = body.lowercase()
        val type = when {
            low.contains("debit") -> "debit"
            low.contains("credit") -> "credit"
            else -> return null
        }
        val amount = amtRe.find(body)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: return null
        val ref = refRe.find(body)?.groupValues?.get(1) ?: ""
        val bal = balRe.find(body)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
        val ts = dtRe.find(body)?.let {
            try {
                val f = SimpleDateFormat("dd-MM-yyyy HH:mm:ss", Locale.US)
                f.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
                f.parse(it.groupValues[1] + " " + it.groupValues[2])?.time
            } catch (e: Exception) {
                null
            }
        }
        return P(type, amount, ref, ts, bal)
    }

    /** Kisi bhi bank / UPI message se (share ya select-text karke) mili jankari. */
    data class S(val amount: Double, val ref: String, val ts: Long?, val name: String, val bal: Double, val org: Boolean)

    private val sRefRe = Regex(
        "(?:upi\\s*ref(?:erence)?(?:\\s*(?:no\\.?|number|id))?|ref(?:erence)?\\s*(?:no\\.?|number|id)?|utr|rrn|" +
            "txn\\s*id|transaction\\s*id)\\s*[:#\\-]?\\s*([A-Za-z0-9]{6,})",
        RegexOption.IGNORE_CASE
    )

    private val utrRe = Regex("UTR\\s*(?:No\\.?|Number)?\\s*[:\\-]?\\s*([0-9]{9,})", RegexOption.IGNORE_CASE)
    private val tidRe = Regex("(?:Transaction|Txn)\\s*ID\\s*[:\\-]?\\s*([A-Za-z0-9]{8,})", RegexOption.IGNORE_CASE)
    private val ocrNameRe = Regex("(?:received\\s+from|paid\\s+by|from)\\s*[:\\n ]\\s*([A-Za-z][A-Za-z .]{1,40})", RegexOption.IGNORE_CASE)
    private val ocrDateRe = Regex(
        "(\\d{1,2})\\s+([A-Za-z]{3})[a-z]*,?\\s+(\\d{4}),?\\s*(?:at\\s*)?(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*([AaPp][Mm])?"
    )
    private val lonelyAmtRe = Regex("(?m)^\\D{0,2}\\s*([0-9][0-9,]{0,8}(?:\\.[0-9]{2})?)\\s*$")

    /** PhonePe receipt ki tasveer se padha text. Jama (received) na ho ya raashi na mile to null. */
    fun parseOcr(text: String): S? {
        val low = text.lowercase()
        val credit = listOf("received", "credited", "paid you", "sent you", "प्राप्त").any { low.contains(it) }
        if (!credit) return null
        var amount = amtRe.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull()
        if (amount == null || amount <= 0) {
            amount = lonelyAmtRe.findAll(text).mapNotNull { it.groupValues[1].replace(",", "").toDoubleOrNull() }
                .firstOrNull { it in 1.0..10000000.0 }
        }
        if (amount == null || amount <= 0) return null
        val ref = utrRe.find(text)?.groupValues?.get(1)
            ?: tidRe.find(text)?.groupValues?.get(1)
            ?: sRefRe.find(text)?.groupValues?.get(1) ?: ""
        val ts = ocrDateRe.find(text)?.let { m ->
            try {
                val mons = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
                val mo = mons.indexOf(m.groupValues[2].lowercase())
                if (mo < 0) null else {
                    var h = m.groupValues[4].toInt()
                    val ap = m.groupValues[7].lowercase()
                    if (ap.isNotEmpty()) h = (h % 12) + (if (ap == "pm") 12 else 0)
                    val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata"))
                    c.clear()
                    c.set(m.groupValues[3].toInt(), mo, m.groupValues[1].toInt(), h, m.groupValues[5].toInt(),
                        m.groupValues[6].ifEmpty { "0" }.toInt())
                    c.timeInMillis
                }
            } catch (e: Exception) {
                null
            }
        }
        var name = ocrNameRe.find(text)?.groupValues?.get(1)?.trim() ?: ""
        if (name.lowercase().let { it.startsWith("upi") || it.startsWith("bank") || it.startsWith("your") }) name = ""
        return S(amount, ref, ts, name, 0.0, text.contains("9476"))
    }

    /** Sirf jama (credit) wale message. Debit ya raashi na mile to null. org = isme 9476 (sanstha ka khata) hai. */
    fun parseShared(text: String): S? {
        val low = text.lowercase()
        val credit = listOf("credited", "credit", "received", "paid you", "sent you", "प्राप्त", "जमा", "मिले")
            .any { low.contains(it) }
        if (!credit) return null
        if (low.contains("debited") || (low.contains("debit") && !low.contains("credit"))) return null
        val amount = amtRe.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: return null
        if (amount <= 0) return null
        val ref = sRefRe.find(text)?.groupValues?.get(1) ?: ""
        val bal = balRe.find(text)?.groupValues?.get(1)?.replace(",", "")?.toDoubleOrNull() ?: 0.0
        val ts = dtRe.find(text)?.let {
            try {
                val f = SimpleDateFormat("dd-MM-yyyy HH:mm:ss", Locale.US)
                f.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
                f.parse(it.groupValues[1] + " " + it.groupValues[2])?.time
            } catch (e: Exception) {
                null
            }
        }
        var name = PP.nameFrom(text)
        // "by UPI Ref 1234..." jaisa kuch naam na samjha jaye
        if (Regex("\\d{4,}").containsMatchIn(name) ||
            name.lowercase().let { it.startsWith("upi") || it.startsWith("neft") || it.startsWith("imps") || it.startsWith("ref") }
        ) name = ""
        return S(amount, ref, ts, name, bal, text.contains("9476"))
    }
}

/** Raashi ke hisaab se pad ki list. Sabse sahi pad sabse upar aata hai. */
object Posts {
    private val all = listOf(
        "केंद्रीय कार्यकारिणी सदस्य",
        "प्रदेश अध्यक्ष एवं उपाध्यक्ष",
        "अन्य प्रदेशों के पदाधिकारी / सदस्य",
        "जनपद अध्यक्ष एवं उपाध्यक्ष",
        "अन्य जनपद के पदाधिकारी / सदस्य",
        "पारिवारिक सदस्य",
        "सामान्य सदस्य",
        "अन्य / सहयोग राशि"
    )

    fun options(amount: Double): List<String> {
        val first = when (amount.toInt()) {
            5100 -> listOf(all[0], all[1])
            2100 -> listOf(all[2], all[3])
            1100 -> listOf(all[4])
            500 -> listOf(all[5])
            100 -> listOf(all[6])
            else -> listOf(all[7])
        }
        return first + all.filter { it !in first }
    }
}
