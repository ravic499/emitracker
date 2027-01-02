package com.ravic.emitracker

import android.content.Context
import android.net.Uri
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.time.LocalDate
import java.math.BigDecimal
import java.time.YearMonth
import java.util.UUID
import java.util.zip.ZipInputStream

data class ExcelImportPreview(
    val accounts: List<Account>,
    val skipped: List<String>,
    val warnings: List<String>,
    val newCount: Int,
    val updatedCount: Int
)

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

private fun parseAmount(value: String): Double? = value.trim()
    .replace(",", "").replace("₹", "").replace(" ", "").toDoubleOrNull()

// Phone numbers are identifiers, not quantities. Expand Excel scientific notation
// and remove an unnecessary trailing .0 without losing any digits.
private fun normalizeMobile(value: String): String {
    val raw = value.trim()
    if (raw.isBlank()) return ""
    return runCatching {
        BigDecimal(raw.replace(",", ""))
            .stripTrailingZeros()
            .toPlainString()
    }.getOrDefault(raw)
}

private fun excelDate(value: String): LocalDate? {
    val v = value.trim()
    if (v.isBlank()) return null
    parseUserDate(v)?.let { return it }
    val serial = v.toDoubleOrNull() ?: return null
    return runCatching { LocalDate.of(1899, 12, 30).plusDays(serial.toLong()) }.getOrNull()
}

private fun buildDefaultSchedule(firstDue: LocalDate, months: Int, total: Double): List<Installment> {
    val emi = total / months
    val firstMonth = YearMonth.from(firstDue)
    return (0 until months).map { n ->
        val month = firstMonth.plusMonths(n.toLong())
        val day = minOf(firstDue.dayOfMonth, month.lengthOfMonth())
        Installment(month.atDay(day).toString(), if (n == months - 1) total - emi * (months - 1) else emi)
    }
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
    require((1..4).all { entries.containsKey("xl/worksheets/sheet$it.xml") }) {
        "Please import the 4-sheet EMI Tracker Excel export (Customers, Installments, Payments and Summary)."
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
    val installmentRows = readXmlRows(entries.getValue("xl/worksheets/sheet2.xml"), shared)
    val paymentRows = readXmlRows(entries.getValue("xl/worksheets/sheet3.xml"), shared)
    require(customerRows.firstOrNull()?.getOrNull(0)?.contains("Showroom Account ID", true) == true &&
        installmentRows.firstOrNull()?.getOrNull(0)?.contains("Showroom Account ID", true) == true &&
        paymentRows.firstOrNull()?.getOrNull(0)?.contains("Showroom Account ID", true) == true) {
        "Sheet headers do not match the EMI Tracker export format."
    }

    val skipped = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    val existingByKey = existing.filter { it.accountId.isNotBlank() }.associateBy { it.accountId.trim().lowercase() }
    val seen = mutableSetOf<String>()
    val importedBase = linkedMapOf<String, Account>()
    var newCount = 0
    var updatedCount = 0

    customerRows.drop(1).forEachIndexed { index, cells ->
        val rowNo = index + 2
        fun c(i: Int) = cells.getOrNull(i - 1)?.trim().orEmpty()
        val accountId = c(1)
        if (accountId.isBlank()) {
            if (cells.any { it.isNotBlank() }) skipped.add("Customers row $rowNo: Showroom Account ID is blank.")
            return@forEachIndexed
        }
        val key = accountId.lowercase()
        if (!seen.add(key)) {
            skipped.add("Customers row $rowNo ($accountId): repeated Account ID in workbook.")
            return@forEachIndexed
        }
        val name = c(3)
        val mobile = normalizeMobile(c(4))
        val address = c(5)
        val staff = c(6)
        val product = c(7)
        val purchaseDate = excelDate(c(8))
        val purchase = parseAmount(c(9))
        val down = parseAmount(c(10))
        val rate = parseAmount(c(12))
        val monthsText = c(13)
        val months = monthsText.toIntOrNull() ?: monthsText.toDoubleOrNull()?.takeIf { it.isFinite() && it % 1.0 == 0.0 }?.toInt()
        val notes = c(19)
        val invalid = mutableListOf<String>()
        if (name.isBlank()) invalid.add("customer name")
        if (mobile.isBlank()) invalid.add("mobile")
        if (product.isBlank()) invalid.add("product")
        if (purchaseDate == null) invalid.add("purchase date")
        if (purchase == null || purchase <= 0) invalid.add("purchase amount")
        if (down == null || down < 0 || (purchase != null && down >= purchase)) invalid.add("down payment")
        if (rate == null || rate < 0) invalid.add("interest rate")
        if (months == null || months !in 1..60) invalid.add("tenure")
        if (invalid.isNotEmpty()) {
            skipped.add("Customers row $rowNo ($accountId): invalid/missing " + invalid.joinToString(", ") + ".")
            return@forEachIndexed
        }
        val old = existingByKey[key]
        val validPurchase = purchase ?: return@forEachIndexed
        val validDown = down ?: return@forEachIndexed
        val validRate = rate ?: return@forEachIndexed
        val validMonths = months ?: return@forEachIndexed
        val validDate = purchaseDate ?: return@forEachIndexed
        val principal = validPurchase - validDown
        val total = principal + principal * validRate / 100.0 * validMonths
        val defaultSchedule = buildDefaultSchedule(validDate.plusMonths(1), validMonths, total)
        val internalId = c(2)
        val id = old?.id ?: internalId.takeIf { candidate -> candidate.isNotBlank() && existing.none { it.id == candidate } } ?: UUID.randomUUID().toString()
        if (old == null) newCount++ else updatedCount++
        importedBase[key] = Account(
            id = id, name = name, mobile = mobile, address = address, product = product,
            purchaseDate = validDate.toString(), purchase = validPurchase, down = validDown,
            principal = principal, rate = validRate, months = validMonths, installments = defaultSchedule,
            collectionMan = staff, accountId = accountId, notes = notes
        )
    }

    val schedules = mutableMapOf<String, MutableMap<Int, Installment>>()
    installmentRows.drop(1).forEachIndexed { index, cells ->
        val rowNo = index + 2
        fun c(i: Int) = cells.getOrNull(i - 1)?.trim().orEmpty()
        val id = c(1)
        if (id.isBlank() && cells.none { it.isNotBlank() }) return@forEachIndexed
        val key = id.lowercase()
        if (key !in importedBase) {
            skipped.add("Installments row $rowNo: Account ID '$id' is not present in the Customers sheet.")
            return@forEachIndexed
        }
        val number = c(3).toIntOrNull()
        val due = excelDate(c(4))
        val amount = parseAmount(c(5))
        if (number == null || number < 1 || due == null || amount == null || amount <= 0) {
            skipped.add("Installments row $rowNo ($id): invalid installment number, due date or amount.")
            return@forEachIndexed
        }
        val bucket = schedules.getOrPut(key) { mutableMapOf() }
        if (bucket.containsKey(number)) {
            skipped.add("Installments row $rowNo ($id): duplicate installment number $number.")
        } else bucket[number] = Installment(due.toString(), amount)
    }

    val paymentsById = mutableMapOf<String, MutableList<Payment>>()
    paymentRows.drop(1).forEachIndexed { index, cells ->
        val rowNo = index + 2
        fun c(i: Int) = cells.getOrNull(i - 1)?.trim().orEmpty()
        val id = c(1)
        if (id.isBlank() && cells.none { it.isNotBlank() }) return@forEachIndexed
        val key = id.lowercase()
        if (key !in importedBase) {
            skipped.add("Payments row $rowNo: Account ID '$id' is not present in the Customers sheet.")
            return@forEachIndexed
        }
        val date = excelDate(c(4))
        val amount = parseAmount(c(5))
        val installmentNumber = c(7).takeIf { it.isNotBlank() }?.toIntOrNull()
        if (date == null || amount == null || amount <= 0 || (c(7).isNotBlank() && (installmentNumber == null || installmentNumber < 1))) {
            skipped.add("Payments row $rowNo ($id): invalid payment date, amount or installment index.")
            return@forEachIndexed
        }
        paymentsById.getOrPut(key) { mutableListOf() }.add(
            Payment(date.toString(), amount, c(6), installmentNumber?.minus(1))
        )
    }

    val result = importedBase.mapNotNull { (key, base) ->
        val scheduleMap = schedules[key]
        val schedule = if (scheduleMap.isNullOrEmpty()) base.installments else {
            val maxNo = scheduleMap.keys.maxOrNull() ?: 0
            if (scheduleMap.size != maxNo || (1..maxNo).any { it !in scheduleMap }) {
                warnings.add("Account ${base.accountId}: installment numbers have gaps; missing rows were not created.")
            }
            (1..maxNo).mapNotNull { scheduleMap[it] }
        }
        if (schedule.isEmpty()) {
            skipped.add("Account ${base.accountId}: no valid installment schedule; account not imported.")
            return@mapNotNull null
        }
        val payments = paymentsById[key].orEmpty().sortedBy { it.date }
        val scheduledTotal = schedule.sumOf { it.amount }
        val paid = payments.sumOf { it.amount }
        if (paid > scheduledTotal + .009) warnings.add("Account ${base.accountId}: payments exceed the imported installment total by ₹%.2f.".format(paid - scheduledTotal))
        rebuildAccountLedger(base.copy(installments = schedule, payments = payments))
    }
    return ExcelImportPreview(result, skipped, warnings, newCount, updatedCount)
}
