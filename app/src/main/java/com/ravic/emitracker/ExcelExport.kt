package com.ravic.emitracker

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private data class ExcelCell(val value: String, val numeric: Boolean = false)

fun exportExcel(context: Context, accounts: List<Account>) {
    val customerRows = mutableListOf(
        listOf("Showroom Account ID","App Internal ID","Customer Name","Mobile","Address","Collection Staff","Product","Purchase Date","Purchase Amount","Down Payment","Principal","Interest Rate (%)","Tenure (Months)","Total Payable","Collected","Outstanding","Overdue","Status","Notes")
    )
    val installmentRows = mutableListOf(
        listOf("Showroom Account ID","Customer Name","Installment No.","Due Date","Installment Amount","Paid","Balance","Status")
    )
    val paymentRows = mutableListOf(
        listOf("Showroom Account ID","Customer Name","Payment No.","Payment Date","Amount","Note","Installment Index")
    )
    accounts.forEach { a ->
        customerRows.add(listOf(a.accountId,a.id,a.name,a.mobile,a.address,a.collectionMan,a.product,a.purchaseDate,
            a.purchase.toString(),a.down.toString(),a.principal.toString(),a.rate.toString(),a.months.toString(),
            a.totalDue.toString(),a.totalPaid.toString(),a.outstanding.toString(),a.overdue.toString(),a.status,a.notes))
        a.installments.forEachIndexed { index, item ->
            installmentRows.add(listOf(a.accountId,a.name,(index+1).toString(),item.due,item.amount.toString(),
                item.paid.toString(),item.balance.toString(),if (item.balance <= .009) "PAID" else if (runCatching { java.time.LocalDate.parse(item.due).isBefore(java.time.LocalDate.now()) }.getOrDefault(false)) "OVERDUE" else "PENDING"))
        }
        a.payments.forEachIndexed { index, payment ->
            paymentRows.add(listOf(a.accountId,a.name,(index+1).toString(),payment.date,payment.amount.toString(),payment.note,payment.installmentIndex?.plus(1)?.toString() ?: ""))
        }
    }
    val summaryRows = listOf(
        listOf("EMI Tracker Export Summary","Value"),
        listOf("Exported At",java.time.LocalDateTime.now().toString()),
        listOf("Total Customers",accounts.size.toString()),
        listOf("Total Installments",accounts.sumOf { it.installments.size }.toString()),
        listOf("Total Payments",accounts.sumOf { it.payments.size }.toString()),
        listOf("Total Purchase Amount",accounts.sumOf { it.purchase }.toString()),
        listOf("Total Payable",accounts.sumOf { it.totalDue }.toString()),
        listOf("Total Collected",accounts.sumOf { it.totalPaid }.toString()),
        listOf("Total Outstanding",accounts.sumOf { it.outstanding }.toString()),
        listOf("Total Overdue",accounts.sumOf { it.overdue }.toString())
    )
    val sheets = listOf(customerRows, installmentRows, paymentRows, summaryRows)
    val file = File(context.cacheDir, "emi_tracker_export_${java.time.LocalDate.now()}.xlsx")
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        fun entry(name: String, value: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(value.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        entry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/worksheets/sheet3.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/worksheets/sheet4.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""")
        entry("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
        entry("xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Customers" sheetId="1" r:id="rId1"/><sheet name="Installments" sheetId="2" r:id="rId2"/><sheet name="Payments" sheetId="3" r:id="rId3"/><sheet name="Summary" sheetId="4" r:id="rId4"/></sheets></workbook>""")
        entry("xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/><Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet3.xml"/><Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet4.xml"/></Relationships>""")
        sheets.forEachIndexed { index, rows ->
            val xml = buildString {
                append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
                rows.forEachIndexed { rowIndex, row ->
                    append("<row r=\"${rowIndex+1}\">")
                    row.forEachIndexed { colIndex, raw ->
                        val ref = excelColumn(colIndex + 1) + (rowIndex + 1)
                        val numeric = rowIndex > 0 && index != 3 && colIndex >= 8 && index == 0 ||
                            rowIndex > 0 && index == 1 && colIndex in 2..6 ||
                            rowIndex > 0 && index == 2 && colIndex in 2..4 ||
                            rowIndex > 1 && index == 3 && colIndex == 1
                        val safe = xmlEscape(raw)
                        if (numeric && raw.toDoubleOrNull() != null) append("<c r=\"$ref\"><v>$safe</v></c>")
                        else append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">$safe</t></is></c>")
                    }
                    append("</row>")
                }
                append("</sheetData></worksheet>")
            }
            entry("xl/worksheets/sheet${index+1}.xml", xml)
        }
    }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".provider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Export EMI Tracker Excel workbook"))
}

private fun excelColumn(number: Int): String {
    var n = number
    var result = ""
    while (n > 0) {
        val rem = (n - 1) % 26
        result = ('A'.code + rem).toChar() + result
        n = (n - 1) / 26
    }
    return result
}

private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&apos;")
