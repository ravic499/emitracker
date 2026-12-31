package com.ravic.emitracker

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Message
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

private val money = java.text.NumberFormat.getCurrencyInstance(Locale("en", "IN"))
private val dateFmt = DateTimeFormatter.ofPattern("dd MMM yyyy")

data class Installment(val due: String, val amount: Double, val paid: Double = 0.0) {
    val balance get() = (amount - paid).coerceAtLeast(0.0)
}
data class Payment(val date: String, val amount: Double, val note: String)
data class Account(
    val id: String, val name: String, val mobile: String, val address: String,
    val product: String, val purchaseDate: String, val purchase: Double, val down: Double,
    val principal: Double, val rate: Double, val months: Int,
    val installments: List<Installment>, val payments: List<Payment> = emptyList()
) {
    val totalDue get() = installments.sumOf { it.amount }
    val totalPaid get() = payments.sumOf { it.amount }
    val outstanding get() = installments.sumOf { it.balance }
    val overdue get() = installments.filter { it.balance > .009 && LocalDate.parse(it.due).isBefore(LocalDate.now()) }.sumOf { it.balance }
    val nextDue get() = installments.firstOrNull { it.balance > .009 }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { EmiApp() } }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmiApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("emi_tracker", 0) }
    var accounts by remember { mutableStateOf(loadAccounts(prefs.getString("accounts", "[]") ?: "[]")) }
    var showAdd by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var showPayment by remember { mutableStateOf(false) }
    fun persist(updated: List<Account>) {
        accounts = updated
        prefs.edit().putString("accounts", encodeAccounts(updated).toString()).apply()
    }
    val current = accounts.firstOrNull { it.id == selected }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (current == null) "EMI Tracker" else current.name, fontWeight = FontWeight.Bold) },
                navigationIcon = { if (current != null) IconButton(onClick = { selected = null }) { Icon(Icons.Default.ArrowBack, "Back") } },
                actions = {
                    if (current == null) {
                        IconButton(onClick = { exportCsv(context, accounts) }) { Icon(Icons.Default.Download, "Export CSV") }
                        IconButton(onClick = { showAdd = true }) { Icon(Icons.Default.Add, "Add customer") }
                    } else {
                        IconButton(onClick = { showPayment = true }) { Icon(Icons.Default.Add, "Record payment") }
                    }
                }
            )
        }
    ) { padding ->
        if (current == null) {
            Dashboard(Modifier.padding(padding), accounts, onSelect = { selected = it }, onAdd = { showAdd = true }, onExport = { exportCsv(context, accounts) })
        } else {
            AccountDetail(Modifier.padding(padding), current,
                onPayment = { showPayment = true },
                onWhatsApp = { sendReminder(context, current) })
        }
    }

    if (showAdd) AddAccountDialog(onDismiss = { showAdd = false }, onSave = { account ->
        persist(accounts + account); showAdd = false
    })
    if (showPayment && current != null) PaymentDialog(current, onDismiss = { showPayment = false }, onSave = { amount, note ->
        val updated = applyPayment(current, amount, note)
        persist(accounts.map { if (it.id == current.id) updated else it })
        showPayment = false
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Dashboard(modifier: Modifier, accounts: List<Account>, onSelect: (String) -> Unit, onAdd: () -> Unit, onExport: () -> Unit) {
    val outstanding = accounts.sumOf { it.outstanding }
    val overdue = accounts.sumOf { it.overdue }
    val upcoming = accounts.sumOf { a -> a.installments.filter { it.balance > .009 && !LocalDate.parse(it.due).isBefore(LocalDate.now()) }.sumOf { it.balance } }
    Column(modifier.fillMaxSize().padding(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCard("Outstanding", money.format(outstanding), Modifier.weight(1f))
            MetricCard("Overdue", money.format(overdue), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        MetricCard("Upcoming dues", money.format(upcoming), Modifier.fillMaxWidth())
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Customer accounts", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text("${accounts.size} accounts", color = MaterialTheme.colorScheme.secondary)
        }
        Spacer(Modifier.height(8.dp))
        if (accounts.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No customer accounts yet", style = MaterialTheme.typography.titleMedium)
                    Text("Add your first appliance purchase to get started.", color = MaterialTheme.colorScheme.secondary)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onAdd) { Icon(Icons.Default.Add, null); Text(" Add customer") }
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(accounts, key = { it.id }) { account ->
                    Card(Modifier.fillMaxWidth().clickable { onSelect(account.id) }, shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(account.name, fontWeight = FontWeight.Bold)
                                    Text("A/c ${account.id.takeLast(6)} · ${account.mobile}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                }
                                StatusPill(if (account.overdue > 0) "OVERDUE" else if (account.outstanding <= .009) "PAID" else "ACTIVE")
                            }
                            Spacer(Modifier.height(8.dp))
                            Row {
                                Column(Modifier.weight(1f)) { Text("Outstanding", style = MaterialTheme.typography.labelSmall); Text(money.format(account.outstanding), fontWeight = FontWeight.SemiBold) }
                                Column(Modifier.weight(1f)) { Text("Monthly EMI", style = MaterialTheme.typography.labelSmall); Text(money.format(account.installments.firstOrNull()?.amount ?: 0.0), fontWeight = FontWeight.SemiBold) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MetricCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(4.dp))
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun StatusPill(text: String) {
    Surface(color = when(text) { "OVERDUE" -> MaterialTheme.colorScheme.errorContainer; "PAID" -> MaterialTheme.colorScheme.tertiaryContainer; else -> MaterialTheme.colorScheme.primaryContainer }, shape = RoundedCornerShape(30.dp)) {
        Text(text, Modifier.padding(horizontal = 9.dp, vertical = 5.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun AccountDetail(modifier: Modifier, account: Account, onPayment: () -> Unit, onWhatsApp: () -> Unit) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(account.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Account ${account.id.takeLast(8)} · ${account.mobile}", color = MaterialTheme.colorScheme.secondary)
            }
            StatusPill(if (account.overdue > 0) "OVERDUE" else if (account.outstanding <= .009) "PAID" else "ACTIVE")
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPayment, modifier = Modifier.weight(1f), enabled = account.outstanding > .009) { Icon(Icons.Default.Add, null); Text(" Payment") }
            OutlinedButton(onClick = onWhatsApp, modifier = Modifier.weight(1f), enabled = account.mobile.isNotBlank()) { Icon(Icons.Default.Message, null); Text(" WhatsApp") }
        }
        Spacer(Modifier.height(14.dp))
        Text("Account summary", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        DetailRow("Product", account.product)
        DetailRow("Purchase date", account.purchaseDate)
        DetailRow("Purchase amount", money.format(account.purchase))
        DetailRow("Down payment", money.format(account.down))
        DetailRow("Financed principal", money.format(account.principal))
        DetailRow("Interest", "${account.rate}% flat per month × ${account.months} months")
        DetailRow("Total interest", money.format(account.totalDue - account.principal))
        DetailRow("Total payable", money.format(account.totalDue))
        DetailRow("Total collected", money.format(account.totalPaid))
        DetailRow("Outstanding", money.format(account.outstanding))
        DetailRow("Overdue", money.format(account.overdue))
        Spacer(Modifier.height(18.dp))
        Text("Installment schedule", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        account.installments.forEachIndexed { index, inst ->
            Card(Modifier.fillMaxWidth().padding(top = 7.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("EMI ${index + 1} · ${LocalDate.parse(inst.due).format(dateFmt)}", fontWeight = FontWeight.SemiBold)
                        Text("Paid ${money.format(inst.paid)} · Balance ${money.format(inst.balance)}", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(money.format(inst.amount), fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Text("Payment history", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        if (account.payments.isEmpty()) Text("No payments recorded yet.", Modifier.padding(10.dp), color = MaterialTheme.colorScheme.secondary)
        account.payments.sortedByDescending { it.date }.forEach {
            ListItem(headlineContent = { Text(money.format(it.amount), fontWeight = FontWeight.SemiBold) }, supportingContent = { Text("${it.date} · ${it.note}") })
            HorizontalDivider()
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.secondary)
        Text(value, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun AddAccountDialog(onDismiss: () -> Unit, onSave: (Account) -> Unit) {
    var name by remember { mutableStateOf("") }
    var mobile by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var product by remember { mutableStateOf("") }
    var purchaseDate by remember { mutableStateOf(LocalDate.now().format(DateTimeFormatter.ISO_DATE)) }
    var purchase by remember { mutableStateOf("") }
    var down by remember { mutableStateOf("0") }
    var rate by remember { mutableStateOf("2") }
    var months by remember { mutableStateOf("10") }
    val principal = (purchase.toDoubleOrNull() ?: 0.0) - (down.toDoubleOrNull() ?: 0.0)
    val valid = name.isNotBlank() && product.isNotBlank() && mobile.isNotBlank() && purchase.toDoubleOrNull() != null && principal > 0 && (months.toIntOrNull() ?: 0) in 1..60 && (rate.toDoubleOrNull() ?: -1.0) >= 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New customer account") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField("Customer / account name", name) { name = it }
                FormField("Mobile number", mobile, KeyboardType.Phone) { mobile = it }
                FormField("Address", address) { address = it }
                FormField("Purchased product", product) { product = it }
                FormField("Purchase date (YYYY-MM-DD)", purchaseDate) { purchaseDate = it }
                FormField("Purchase amount (₹)", purchase, KeyboardType.Decimal) { purchase = it }
                FormField("Down payment (₹)", down, KeyboardType.Decimal) { down = it }
                FormField("Monthly flat interest (%)", rate, KeyboardType.Decimal) { rate = it }
                FormField("Tenure (months)", months, KeyboardType.Number) { months = it }
                Text("Financed: ${money.format(principal.coerceAtLeast(0.0))}", fontWeight = FontWeight.Bold)
                val m = months.toIntOrNull() ?: 0
                val r = rate.toDoubleOrNull() ?: 0.0
                if (principal > 0 && m > 0) {
                    val total = principal * r / 100.0 * m
                    Text("Interest: ${money.format(total)} · EMI: ${money.format((principal + total) / m)}", color = MaterialTheme.colorScheme.primary)
                }
                Text("Flat interest is calculated on the original financed principal for every month.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = { Button(enabled = valid, onClick = {
            val p = principal
            val n = months.toInt()
            val monthlyInterest = p * rate.toDouble() / 100.0
            val emi = (p + monthlyInterest * n) / n
            val start = runCatching { LocalDate.parse(purchaseDate) }.getOrElse { LocalDate.now() }
            val schedule = (1..n).map { i ->
                val ym = YearMonth.from(start).plusMonths(i.toLong())
                val day = minOf(start.dayOfMonth, ym.lengthOfMonth())
                Installment(ym.atDay(day).toString(), if (i == n) p + monthlyInterest*n - emi*(n-1) else emi)
            }
            onSave(Account(java.util.UUID.randomUUID().toString(), name.trim(), mobile.trim(), address.trim(), product.trim(), start.toString(), purchase.toDouble(), down.toDoubleOrNull() ?: 0.0, p, rate.toDouble(), n, schedule))
        }) { Text("Create account") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun FormField(label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, onValue: (String) -> Unit) {
    OutlinedTextField(value, onValue, label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}

@Composable
fun PaymentDialog(account: Account, onDismiss: () -> Unit, onSave: (Double, String) -> Unit) {
    var amount by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("Collection") }
    val value = amount.toDoubleOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Record payment") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Outstanding: ${money.format(account.outstanding)}")
                FormField("Amount received (₹)", amount, KeyboardType.Decimal) { amount = it }
                FormField("Note / receipt reference", note) { note = it }
                Text("Payment is allocated to the oldest unpaid EMI first.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = { Button(enabled = value != null && value > 0 && value <= account.outstanding + .009, onClick = { onSave(value!!, note) }) { Text("Save payment") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

fun applyPayment(account: Account, amount: Double, note: String): Account {
    var remaining = amount
    val updated = account.installments.map { item ->
        val allocation = minOf(item.balance, remaining)
        remaining -= allocation
        item.copy(paid = item.paid + allocation)
    }
    return account.copy(installments = updated, payments = account.payments + Payment(LocalDate.now().toString(), amount, note))
}

fun sendReminder(context: android.content.Context, account: Account) {
    val next = account.nextDue
    val msg = if (next == null) "Hello ${account.name}, your EMI account is fully paid. Thank you." else
        "Hello ${account.name}, your appliance EMI payment reminder. Outstanding: ${money.format(account.outstanding)}. Overdue: ${money.format(account.overdue)}. Next unpaid instalment due ${next.due}: ${money.format(next.balance)}. Please contact the showroom. Thank you."
    val digits = account.mobile.filter { it.isDigit() }
    val url = "https://wa.me/${if (digits.length == 10) "91" else ""}$digits?text=${Uri.encode(msg)}"
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}

fun exportCsv(context: android.content.Context, accounts: List<Account>) {
    val rows = mutableListOf("Account ID,Name,Mobile,Product,Purchase Date,Purchase Amount,Down Payment,Principal,Total Payable,Collected,Outstanding,Overdue")
    accounts.forEach { a ->
        rows.add(listOf(a.id,a.name,a.mobile,a.product,a.purchaseDate,a.purchase,a.down,a.principal,a.totalDue,a.totalPaid,a.outstanding,a.overdue).joinToString(",") { "\"${it.toString().replace("\"", "\"\"")}\"" })
    }
    val file = java.io.File(context.cacheDir, "emi_accounts.csv")
    file.writeText(rows.joinToString("\n"))
    val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".provider", file)
    val intent = Intent(Intent.ACTION_SEND).apply { type = "text/csv"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    context.startActivity(Intent.createChooser(intent, "Export EMI accounts"))
}

fun encodeAccounts(accounts: List<Account>): JSONArray = JSONArray().apply {
    accounts.forEach { a ->
        put(JSONObject().apply {
            put("id",a.id); put("name",a.name); put("mobile",a.mobile); put("address",a.address); put("product",a.product)
            put("purchaseDate",a.purchaseDate); put("purchase",a.purchase); put("down",a.down); put("principal",a.principal); put("rate",a.rate); put("months",a.months)
            put("installments", JSONArray().apply { a.installments.forEach { put(JSONObject().put("due",it.due).put("amount",it.amount).put("paid",it.paid)) } })
            put("payments", JSONArray().apply { a.payments.forEach { put(JSONObject().put("date",it.date).put("amount",it.amount).put("note",it.note)) } })
        })
    }
}

fun loadAccounts(raw: String): List<Account> = runCatching {
    val array = JSONArray(raw)
    (0 until array.length()).map { i ->
        val o = array.getJSONObject(i)
        val inst = o.getJSONArray("installments")
        val payments = o.getJSONArray("payments")
        Account(o.getString("id"),o.getString("name"),o.optString("mobile"),o.optString("address"),o.optString("product"),o.getString("purchaseDate"),o.getDouble("purchase"),o.getDouble("down"),o.getDouble("principal"),o.getDouble("rate"),o.getInt("months"),
            (0 until inst.length()).map { j -> inst.getJSONObject(j).let { Installment(it.getString("due"),it.getDouble("amount"),it.getDouble("paid")) } },
            (0 until payments.length()).map { j -> payments.getJSONObject(j).let { Payment(it.getString("date"),it.getDouble("amount"),it.optString("note")) } })
    }
}.getOrDefault(emptyList())
