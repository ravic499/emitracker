package com.ravic.emitracker

import android.content.Context
import android.net.Uri
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.time.LocalDate
import java.time.YearMonth
import java.util.zip.ZipInputStream

data class ExcelImportPreview(val accounts: List<Account>, val skipped: List<String>, val warnings: List<String>)

private fun colIndex(reference: String): Int {
    var result = 0
    reference.takeWhile { it.isLetter() }.uppercase().forEach { result = result * 26 + (it - 'A' + 1) }
    return result
}

private fun readXmlRows(xml: String, shared: List<String>): List<List<String>> {
    val parser = Xml.newPullParser()
    parser.setInput(xml.reader())
    val rows = mutableListOf<List<String>>()
    var row: MutableMap<Int, String>? = null
    var cellIndex = 0
    var cellType = ""
    var inValue = false
    var inText = false
    val text = StringBuilder()
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> when (parser.name) {
                "row" -> row = mutableMapOf()
                "c" -> {
                    cellIndex = colIndex(parser.getAttributeValue(null, "r") ?: "A1")
                    cellType = parser.getAttributeValue(null, "t") ?: ""
                    text.setLength(0)
                }
                "v" -> inValue = true
                "t" -> inText = true
            }
            XmlPullParser.TEXT -> if (inValue || inText) text.append(parser.text)
            XmlPullParser.END_TAG -> when (parser.name) {
                "v" -> inValue = false
                "t" -> inText = false
                "c" -> {
                    val raw = text.toString()
                    val value = if (cellType == "s") shared.getOrNull(raw.toIntOrNull() ?: -1).orEmpty() else raw
                    row?.set(cellIndex, value)
                }
                "row" -> {
                    val current = row ?: mutableMapOf()
                    val max = current.keys.maxOrNull() ?: 0
                    rows.add((1..max).map { current[it].orEmpty() })
                    row = null
                }
            }
        }
        event = parser.next()
    }
    return rows
}

private fun parseAmount(value: String): Double? {
    val cleaned = value.trim()
        .replace(",", "")
        .replace("₹", "")
        .replace(" ", "")
    return cleaned.toDoubleOrNull()
}

private fun excelDate(value: String): LocalDate? {
    val v = value.trim()
    if (v.isBlank()) return null
    parseUserDate(v)?.let { return it }
    val serial = v.toDoubleOrNull() ?: return null
    return runCatching { LocalDate.of(1899, 12, 30).plusDays(serial.toLong()) }.getOrNull()
}

fun parseExcelImport(context: Context, uri: Uri, existing: List<Account>): ExcelImportPreview {
    val entries = mutableMapOf<String, String>()
    ZipInputStream(context.contentResolver.openInputStream(uri) ?: error("Cannot open the Excel file.")).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            if (!entry.isDirectory) entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            zip.closeEntry()
        }
    }
    require(entries.containsKey("xl/worksheets/sheet1.xml") && entries.containsKey("xl/worksheets/sheet2.xml")) {
        "This does not look like the EMI Tracker import template. Please use the provided Excel template."
    }
    val sharedXml = entries["xl/sharedStrings.xml"]
    val shared = if (sharedXml != null) {
        val p = Xml.newPullParser()
        p.setInput(sharedXml.reader())
        val values = mutableListOf<String>()
        var inItem = false
        val b = StringBuilder()
        var e = p.eventType
        while (e != XmlPullParser.END_DOCUMENT) {
            if (e == XmlPullParser.START_TAG && p.name == "si") { inItem = true; b.setLength(0) }
            else if (e == XmlPullParser.TEXT && inItem) b.append(p.text)
            else if (e == XmlPullParser.END_TAG && p.name == "si") { values.add(b.toString()); inItem = false }
            e = p.next()
        }
        values
    } else emptyList()

    val customerRows = readXmlRows(entries.getValue("xl/worksheets/sheet1.xml"), shared)
    val paymentRows = readXmlRows(entries.getValue("xl/worksheets/sheet2.xml"), shared)
    require(customerRows.isNotEmpty() && customerRows.first().firstOrNull()?.contains("Account ID", true) == true) {
        "Customers sheet headers do not match the EMI Tracker import template."
    }
    require(paymentRows.isNotEmpty() && paymentRows.first().firstOrNull()?.contains("Account ID", true) == true) {
        "Payments sheet headers do not match the EMI Tracker import template."
    }

    val skipped = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    val existingIds = existing.map { it.accountId.trim().lowercase() }.filter { it.isNotBlank() }.toMutableSet()
    val seenIds = mutableSetOf<String>()
    val customers = linkedMapOf<String, Account>()

    customerRows.drop(1).forEachIndexed { index, cells ->
        val rowNo = index + 2
        fun c(i: Int) = cells.getOrNull(i - 1)?.trim().orEmpty()
        val accountId = c(1)
        if (accountId.isBlank()) {
            if (cells.any { it.isNotBlank() }) skipped.add("Customers row $rowNo: Account ID is blank.")
            return@forEachIndexed
        }
        val key = accountId.lowercase()
        if (key in existingIds || key in seenIds) {
            skipped.add("Customers row $rowNo: duplicate Account ID '$accountId' (already in app or repeated in this file).")
            seenIds.add(key)
            return@forEachIndexed
        }
        seenIds.add(key)
        val name = c(2)
        val mobile = c(3)
        val address = c(4)
        val product = c(5)
        val purchaseDate = excelDate(c(6))
        val purchase = parseAmount(c(7))
        val down = parseAmount(c(8))
        val rate = parseAmount(c(9))
        val monthsText = c(10)
        val months = monthsText.toIntOrNull() ?: monthsText.toDoubleOrNull()?.takeIf { it.isFinite() && it % 1.0 == 0.0 }?.toInt()
        val firstDue = excelDate(c(11)) ?: purchaseDate?.plusMonths(1)
        val staff = c(12)
        val notes = c(13)
        val invalidFields = mutableListOf<String>()
        if (name.isBlank()) invalidFields.add("customer name")
        if (mobile.isBlank()) invalidFields.add("mobile")
        if (product.isBlank()) invalidFields.add("product")
        if (purchaseDate == null) invalidFields.add("purchase date")
        if (purchase == null || purchase <= 0) invalidFields.add("purchase amount")
        if (down == null || down < 0 || (purchase != null && down >= purchase)) invalidFields.add("down payment")
        if (rate == null || rate < 0) invalidFields.add("monthly interest rate")
        if (months == null || months !in 1..60) invalidFields.add("tenure (must be a whole number from 1 to 60)")
        if (firstDue == null) invalidFields.add("first EMI due date")
        if (invalidFields.isNotEmpty()) {
            skipped.add("Customers row $rowNo ($accountId): invalid/missing " + invalidFields.joinToString(", ") + ".")
            return@forEachIndexed
        }
        val validPurchaseDate = purchaseDate ?: return@forEachIndexed
        val validPurchase = purchase ?: return@forEachIndexed
        val validDown = down ?: return@forEachIndexed
        val validRate = rate ?: return@forEachIndexed
        val validMonths = months ?: return@forEachIndexed
        val validFirstDue = firstDue ?: return@forEachIndexed
        val principal = validPurchase - validDown
        val interest = principal * validRate / 100.0 * validMonths
        val total = principal + interest
        val emi = total / validMonths
        val firstMonth = YearMonth.from(validFirstDue)
        val schedule = (0 until validMonths).map { n ->
            val month = firstMonth.plusMonths(n.toLong())
            val day = minOf(validFirstDue.dayOfMonth, month.lengthOfMonth())
            Installment(month.atDay(day).toString(), if (n == validMonths - 1) total - emi * (validMonths - 1) else emi)
        }
        customers[key] = Account(
            id = java.util.UUID.randomUUID().toString(), name = name, mobile = mobile, address = address,
            product = product, purchaseDate = validPurchaseDate.toString(), purchase = validPurchase, down = validDown,
            principal = principal, rate = validRate, months = validMonths, installments = schedule,
            collectionMan = staff, accountId = accountId, notes = notes
        )
    }

    val paymentsById = mutableMapOf<String, MutableList<Payment>>()
    paymentRows.drop(1).forEachIndexed { index, cells ->
        val rowNo = index + 2
        fun c(i: Int) = cells.getOrNull(i - 1)?.trim().orEmpty()
        val id = c(1)
        if (id.isBlank() && cells.none { it.isNotBlank() }) return@forEachIndexed
        val key = id.lowercase()
        if (key !in customers) {
            if (id.isNotBlank() || cells.any { it.isNotBlank() }) skipped.add("Payments row $rowNo: Account ID '$id' is not a newly imported customer; payment was not imported.")
            return@forEachIndexed
        }
        val date = excelDate(c(2))
        val amount = parseAmount(c(3))
        if (date == null || amount == null || amount <= 0) {
            skipped.add("Payments row $rowNo ($id): invalid or missing payment date/amount.")
            return@forEachIndexed
        }
        val note = listOf(c(4), c(5)).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Imported payment" }
        paymentsById.getOrPut(key) { mutableListOf() }.add(Payment(date.toString(), amount, note))
    }

    val imported = customers.map { (key, account) ->
        val payments = paymentsById[key].orEmpty().sortedBy { it.date }
        val paid = payments.sumOf { it.amount }
        if (paid > account.totalDue + 0.009) warnings.add("Account ${account.accountId}: imported payments exceed scheduled total by ₹%.2f.".format(paid - account.totalDue))
        rebuildAccountLedger(account.copy(payments = payments))
    }
    return ExcelImportPreview(imported, skipped, warnings)
}
