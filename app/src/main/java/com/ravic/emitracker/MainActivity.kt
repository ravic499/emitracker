package com.ravic.emitracker

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
data class Payment(val date: String, val amount: Double, val note: String, val installmentIndex: Int? = null)
data class Account(
    val id: String, val name: String, val mobile: String, val address: String,
    val product: String, val purchaseDate: String, val purchase: Double, val down: Double,
    val principal: Double, val rate: Double, val months: Int,
    val installments: List<Installment>, val payments: List<Payment> = emptyList(), val collectionMan: String = "", val accountId: String = "", val notes: String = ""
) {
    val totalDue get() = installments.sumOf { it.amount }
    val totalPaid get() = payments.sumOf { it.amount }
    val outstanding get() = installments.sumOf { it.balance }
    val overdue get() = installments.filter { it.balance > .009 && (runCatching { LocalDate.parse(it.due) }.getOrNull()?.isBefore(LocalDate.now()) == true) }.sumOf { it.balance }
    val status get() = if (outstanding <= .009) "PAID" else if (overdue > .009) "OVERDUE" else "ACTIVE"
    val nextDue get() = installments.firstOrNull { it.balance > .009 }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { EmiApp() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmiApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("emi_tracker", 0) }
    val database = remember { Room.databaseBuilder(context.applicationContext, EmiDatabase::class.java, "emi_tracker.db").build() }
    val scope = rememberCoroutineScope()
    val writeMutex = remember { Mutex() }
    var accounts by remember { mutableStateOf(emptyList<Account>()) }
    var dataReady by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        try {
            val loaded = withContext(Dispatchers.IO) {
                val dao = database.accountDao()
                var rows = dao.getAll()
                if (rows.isEmpty() && !prefs.getBoolean("room_migrated", false)) {
                    val legacy = loadAccounts(prefs.getString("accounts", "[]") ?: "[]")
                    if (legacy.isNotEmpty()) {
                        dao.upsertAll(legacy.map { AccountEntity(it.id, encodeAccounts(listOf(it)).toString()) })
                    }
                    prefs.edit().putBoolean("room_migrated", true).apply()
                    rows = dao.getAll()
                } else if (rows.isNotEmpty()) {
                    prefs.edit().putBoolean("room_migrated", true).apply()
                }
                rows.mapNotNull { loadAccounts(it.payload).firstOrNull() }
            }
            accounts = loaded
            dataReady = true
        } catch (error: Exception) {
            loadError = error.message ?: "Could not open the local database."
        }
    }
    var showAdd by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var showPayment by remember { mutableStateOf(false) }
    var showEdit by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<List<Account>?>(null) }
    var pendingExcelImport by remember { mutableStateOf<ExcelImportPreview?>(null) }

    val backupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            runCatching {
                val backup = JSONObject().apply {
                    put("app", "EMI Tracker")
                    put("schemaVersion", 1)
                    put("createdAt", java.time.Instant.now().toString())
                    put("accounts", encodeAccounts(accounts))
                }
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(backup.toString(2)) }
                    ?: error("Could not open the selected file.")
            }.onSuccess { Toast.makeText(context, "Full backup saved successfully.", Toast.LENGTH_LONG).show() }
             .onFailure { Toast.makeText(context, "Backup failed: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }
    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("Could not read the selected file.")
                val root = JSONObject(raw)
                val backupVersion = root.optInt("schemaVersion", 1)
                require(backupVersion >= 1) { "Unsupported or invalid backup file." }
                val array = root.optJSONArray("accounts") ?: JSONArray()
                val restored = loadAccounts(array.toString())
                require(restored.size == array.length()) { "The backup contains invalid customer data." }
                pendingRestore = restored
            }.onFailure { Toast.makeText(context, "Restore failed: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }
    val importExcelLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val preview = withContext(Dispatchers.IO) { parseExcelImport(context, uri, accounts) }
                    pendingExcelImport = preview
                } catch (error: Exception) {
                    Toast.makeText(context, "Excel import failed: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    fun persist(updated: List<Account>) {
        val previous = accounts
        accounts = updated
        scope.launch {
            writeMutex.withLock {
                try {
                    withContext(Dispatchers.IO) {
                        val oldById = previous.associateBy { it.id }
                        val newById = updated.associateBy { it.id }
                        val changed = updated.filter { oldById[it.id] != it }
                        if (changed.isNotEmpty()) {
                            database.accountDao().upsertAll(changed.map {
                                AccountEntity(it.id, encodeAccounts(listOf(it)).toString())
                            })
                        }
                        val removed = previous.map { it.id }.filterNot { newById.containsKey(it) }
                        if (removed.isNotEmpty()) database.accountDao().deleteByIds(removed)
                    }
                } catch (error: Exception) {
                    accounts = previous
                    Toast.makeText(context, "Could not save changes: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    val current = accounts.firstOrNull { it.id == selected }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (current == null) "EMI Tracker" else current.name, fontWeight = FontWeight.Bold) },
                navigationIcon = { if (current != null) IconButton(onClick = { selected = null }) { Icon(Icons.Default.ArrowBack, "Back") } },
                actions = {
                    if (current == null) {
                        TextButton(onClick = { importExcelLauncher.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream")) }) { Text("Import") }
                        IconButton(onClick = { exportExcel(context, accounts) }) { Icon(Icons.Default.Download, "Export Excel") }
                        TextButton(onClick = { backupLauncher.launch("emi_tracker_backup_${LocalDate.now()}.json") }) { Text("Backup") }
                        TextButton(onClick = { restoreLauncher.launch(arrayOf("application/json", "text/json", "application/octet-stream")) }) { Text("Restore") }
                        IconButton(onClick = { showAdd = true }) { Icon(Icons.Default.Add, "Add customer") }
                    } else {
                        TextButton(onClick = { showEdit = true }) { Text("Edit") }
                        TextButton(onClick = { confirmDelete = true }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
                        IconButton(onClick = { showPayment = true }) { Icon(Icons.Default.Add, "Record payment") }
                    }
                }
            )
        }
    ) { padding ->
        when {
            loadError != null -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("Database error: ${loadError}", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(24.dp))
            }
            !dataReady -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            current == null -> Dashboard(Modifier.padding(padding), accounts, onSelect = { selected = it }, onAdd = { showAdd = true }, onExport = { exportExcel(context, accounts) })
            else -> AccountDetail(Modifier.padding(padding), current,
                onPayment = { showPayment = true },
                onUpdate = { updated -> persist(accounts.map { if (it.id == updated.id) updated else it }) })
        }
    }

    if (showAdd) AddAccountDialog(onDismiss = { showAdd = false }, onSave = { account ->
        persist(accounts + account); showAdd = false
    })
    if (showEdit && current != null) EditAccountDialog(current, onDismiss = { showEdit = false }, onSave = { edited ->
        persist(accounts.map { if (it.id == edited.id) edited else it })
        showEdit = false
    })
    if (confirmDelete && current != null) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete customer account?") },
        text = { Text("This permanently deletes ${current.name}'s account, EMI schedule and all ${current.payments.size} payment records from this device. Export a CSV or create a JSON backup first if you may need these records.") },
        confirmButton = {
            Button(onClick = {
                persist(accounts.filterNot { it.id == current.id })
                selected = null
                confirmDelete = false
                Toast.makeText(context, "Customer account deleted.", Toast.LENGTH_LONG).show()
            }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Delete permanently") }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
    )
    if (pendingExcelImport != null) {
        val preview = pendingExcelImport!!
        AlertDialog(
            onDismissRequest = { pendingExcelImport = null },
            title = { Text("Review Excel import") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (preview.accounts.isEmpty()) "No valid customer accounts found. See skipped rows below." else "${preview.newCount} new and ${preview.updatedCount} existing customer accounts ready.", fontWeight = FontWeight.Bold)
                    Text("Customers, Installments and Payments sheets will be synced for accounts listed in this workbook. Accounts not listed remain unchanged.")
                    Text("Payment records in the workbook replace the app's payment history for those listed accounts. Deleting a payment row in Excel deletes that receipt on import.")
                    Text("Payments found: ${preview.accounts.sumOf { it.payments.size }}")

                    if (preview.warnings.isNotEmpty()) {
                        Text("Warnings", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                        preview.warnings.take(5).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                    }
                    if (preview.skipped.isNotEmpty()) {
                        Text("${preview.skipped.size} rows skipped", fontWeight = FontWeight.Bold)
                        preview.skipped.take(8).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                        if (preview.skipped.size > 8) Text("And ${preview.skipped.size - 8} more skipped rows.", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Create a fresh JSON backup before confirming. Import cannot replace existing accounts, but you should still keep a backup.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val merged = accounts.map { current ->
                        preview.accounts.firstOrNull { it.id == current.id } ?: current
                    }.toMutableList()
                    preview.accounts.filter { imported -> accounts.none { it.id == imported.id } }.forEach { merged.add(it) }
                    persist(merged)
                    pendingExcelImport = null
                    Toast.makeText(context, "Excel sync complete: ${preview.newCount} new, ${preview.updatedCount} updated.", Toast.LENGTH_LONG).show()
                }, enabled = preview.accounts.isNotEmpty()) { Text("Sync ${preview.accounts.size} accounts") }
            },
            dismissButton = { TextButton(onClick = { pendingExcelImport = null }) { Text("Cancel") } }
        )
    }
    if (pendingRestore != null) {
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Replace all app data?") },
            text = { Text("This backup contains ${pendingRestore!!.size} customer accounts. Restoring it will replace every customer account and payment currently stored on this device. This cannot be undone. Create a backup of the current data first if you may need it.") },
            confirmButton = {
                Button(onClick = {
                    persist(pendingRestore!!)
                    pendingRestore = null
                    selected = null
                    Toast.makeText(context, "Backup restored successfully.", Toast.LENGTH_LONG).show()
                }) { Text("Replace and restore") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } }
        )
    }
    if (showPayment && current != null) PaymentDialog(current, onDismiss = { showPayment = false }, onSave = { amount, receiptDate, note ->
        val updated = applyPayment(current, amount, receiptDate, note)
        persist(accounts.map { if (it.id == current.id) updated else it })
        showPayment = false
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Dashboard(modifier: Modifier, accounts: List<Account>, onSelect: (String) -> Unit, onAdd: () -> Unit, onExport: () -> Unit) {
    val outstanding = accounts.sumOf { it.outstanding }
    val overdue = accounts.sumOf { it.overdue }
    val upcoming = accounts.sumOf { a -> a.installments.filter { it.balance > .009 && (runCatching { LocalDate.parse(it.due) }.getOrNull()?.isBefore(LocalDate.now()) == false) }.sumOf { it.balance } }
    var search by remember { mutableStateOf("") }
    var selectedStatuses by remember { mutableStateOf(setOf("PAID", "ACTIVE", "OVERDUE")) }
    val filteredAccounts = accounts.filter { a ->
        val q = search.trim()
        a.status in selectedStatuses && (q.isBlank() || listOf(a.name, a.accountId, a.id, a.id.takeLast(8), a.address, a.collectionMan).any { it.contains(q, ignoreCase = true) })
    }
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
        OutlinedTextField(value = search, onValueChange = { search = it }, label = { Text("Search name, account ID, address or collection staff") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Spacer(Modifier.height(8.dp))
        Text("Filter by EMI status", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.secondary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = selectedStatuses.size == 3, onClick = { selectedStatuses = if (selectedStatuses.size == 3) emptySet() else setOf("PAID", "ACTIVE", "OVERDUE") }, label = { Text("All") })
            FilterChip(selected = "PAID" in selectedStatuses, onClick = { selectedStatuses = if ("PAID" in selectedStatuses) selectedStatuses - "PAID" else selectedStatuses + "PAID" }, label = { Text("Paid") })
            FilterChip(selected = "ACTIVE" in selectedStatuses, onClick = { selectedStatuses = if ("ACTIVE" in selectedStatuses) selectedStatuses - "ACTIVE" else selectedStatuses + "ACTIVE" }, label = { Text("Active") })
            FilterChip(selected = "OVERDUE" in selectedStatuses, onClick = { selectedStatuses = if ("OVERDUE" in selectedStatuses) selectedStatuses - "OVERDUE" else selectedStatuses + "OVERDUE" }, label = { Text("Overdue") })
        }
        Text("${filteredAccounts.size} of ${accounts.size} accounts shown", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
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
            if (filteredAccounts.isEmpty()) Text("No matching customer accounts.", color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(12.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(filteredAccounts, key = { it.id }) { account ->
                    Card(Modifier.fillMaxWidth().clickable { onSelect(account.id) }, shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(account.name, fontWeight = FontWeight.Bold)
                                    Text("Showroom ID: ${account.accountId.ifBlank { "Not set" }} · ${account.mobile}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                }
                                StatusPill(account.status)
                            }
                            if (account.address.isNotBlank()) Text("Address: ${account.address}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                            if (account.collectionMan.isNotBlank()) Text("Collection staff: ${account.collectionMan}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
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
fun AccountDetail(modifier: Modifier, account: Account, onPayment: () -> Unit, onUpdate: (Account) -> Unit) {
    val context = LocalContext.current
    var editingPaymentIndex by remember(account.id) { mutableStateOf<Int?>(null) }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(account.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Showroom Account ID: ${account.accountId.ifBlank { "Not set" }}", color = MaterialTheme.colorScheme.secondary)
                Text("App reference: ${account.id.takeLast(8)} · ${account.mobile}", color = MaterialTheme.colorScheme.secondary)
            }
            StatusPill(if (account.overdue > 0) "OVERDUE" else if (account.outstanding <= .009) "PAID" else "ACTIVE")
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = onPayment, modifier = Modifier.fillMaxWidth(), enabled = account.outstanding > .009) {
            Icon(Icons.Default.Add, null); Text(" Record payment")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                val number = account.mobile.trim()
                if (number.count { it.isDigit() } < 5) {
                    Toast.makeText(context, "Customer mobile number is missing or invalid.", Toast.LENGTH_SHORT).show()
                } else {
                    val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${number}"))
                    runCatching { context.startActivity(dialIntent) }
                        .onFailure { Toast.makeText(context, "Could not open the phone dialler.", Toast.LENGTH_SHORT).show() }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Call customer · ${account.mobile}")
        }
        Spacer(Modifier.height(14.dp))
        Text("Account summary", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        DetailRow("Showroom account ID", account.accountId.ifBlank { "Not set" })
        DetailRow("Product", account.product)
        if (account.address.isNotBlank()) DetailRow("Customer address", account.address)
        if (account.collectionMan.isNotBlank()) DetailRow("Collection staff", account.collectionMan)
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
                    Column(horizontalAlignment = Alignment.End) {
                        Text(money.format(inst.amount), fontWeight = FontWeight.Bold)
                        if (inst.balance > .009) {
                            TextButton(onClick = { onUpdate(markInstallmentPaid(account, index)) }) { Text("Mark paid") }
                        } else {
                            Text("PAID", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Text("Payment history", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        if (account.payments.isEmpty()) Text("No payments recorded yet.", Modifier.padding(10.dp), color = MaterialTheme.colorScheme.secondary)
        account.payments.mapIndexed { index, payment -> index to payment }.sortedByDescending { it.second.date }.forEach { (index, payment) ->
            ListItem(
                headlineContent = { Text(money.format(payment.amount), fontWeight = FontWeight.SemiBold) },
                supportingContent = { Text("${payment.date} · ${payment.note}${payment.installmentIndex?.let { " · EMI ${it + 1}" } ?: ""}") },
                trailingContent = { TextButton(onClick = { editingPaymentIndex = index }) { Text("Edit") } }
            )
            HorizontalDivider()
        }
        Spacer(Modifier.height(20.dp))
    }
    editingPaymentIndex?.let { index ->
        val payment = account.payments.getOrNull(index)
        if (payment != null) EditPaymentDialog(payment,
            onDismiss = { editingPaymentIndex = null },
            onSave = { edited ->
                val changed = account.payments.toMutableList().also { it[index] = edited }
                onUpdate(rebuildAccountLedger(account.copy(payments = changed)))
                editingPaymentIndex = null
            },
            onDelete = {
                val changed = account.payments.toMutableList().also { it.removeAt(index) }
                onUpdate(rebuildAccountLedger(account.copy(payments = changed)))
                editingPaymentIndex = null
            })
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
    var accountId by remember { mutableStateOf("") }
    var mobile by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var collectionMan by remember { mutableStateOf("") }
    var product by remember { mutableStateOf("") }
    var purchaseDate by remember { mutableStateOf(LocalDate.now().format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))) }
    var purchase by remember { mutableStateOf("") }
    var down by remember { mutableStateOf("0") }
    var rate by remember { mutableStateOf("2") }
    var months by remember { mutableStateOf("10") }
    val principal = (purchase.toDoubleOrNull() ?: 0.0) - (down.toDoubleOrNull() ?: 0.0)
    val parsedPurchaseDate = parseUserDate(purchaseDate)
    val valid = name.isNotBlank() && product.isNotBlank() && mobile.isNotBlank() && parsedPurchaseDate != null && purchase.toDoubleOrNull() != null && principal > 0 && (months.toIntOrNull() ?: 0) in 1..60 && (rate.toDoubleOrNull() ?: -1.0) >= 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New customer account") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField("Customer / account name", name) { name = it }
                FormField("Showroom Account ID (optional)", accountId) { accountId = it }
                FormField("Mobile number", mobile, KeyboardType.Phone) { mobile = it }
                FormField("Customer address", address) { address = it }
                FormField("Collection staff name", collectionMan) { collectionMan = it }
                FormField("Purchased product", product) { product = it }
                FormField("Purchase date (DD-MM-YYYY)", purchaseDate) { purchaseDate = it }
                Text("The first EMI will be due in the month immediately after the purchase date.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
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
            val start = parsedPurchaseDate!!
            val schedule = (1..n).map { i ->
                val ym = YearMonth.from(start).plusMonths(i.toLong())
                val day = minOf(start.dayOfMonth, ym.lengthOfMonth())
                Installment(ym.atDay(day).toString(), if (i == n) p + monthlyInterest*n - emi*(n-1) else emi)
            }
            onSave(Account(java.util.UUID.randomUUID().toString(), name.trim(), mobile.trim(), address.trim(), product.trim(), start.toString(), purchase.toDouble(), down.toDoubleOrNull() ?: 0.0, p, rate.toDouble(), n, schedule, collectionMan = collectionMan.trim(), accountId = accountId.trim()))
        }) { Text("Create account") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun EditAccountDialog(account: Account, onDismiss: () -> Unit, onSave: (Account) -> Unit) {
    var name by remember(account.id) { mutableStateOf(account.name) }
    var accountId by remember(account.id) { mutableStateOf(account.accountId) }
    var mobile by remember(account.id) { mutableStateOf(account.mobile) }
    var address by remember(account.id) { mutableStateOf(account.address) }
    var product by remember(account.id) { mutableStateOf(account.product) }
    var collectionMan by remember(account.id) { mutableStateOf(account.collectionMan) }
    val valid = name.isNotBlank() && mobile.isNotBlank() && product.isNotBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit customer details") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField("Customer / account name", name) { name = it }
                FormField("Showroom Account ID (optional)", accountId) { accountId = it }
                FormField("Mobile number", mobile, KeyboardType.Phone) { mobile = it }
                FormField("Customer address", address) { address = it }
                FormField("Purchased product", product) { product = it }
                FormField("Collection staff name", collectionMan) { collectionMan = it }
                Text("Purchase amount, EMI terms and payment history are kept unchanged to protect the existing account ledger.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = { Button(enabled = valid, onClick = { onSave(account.copy(name = name.trim(), accountId = accountId.trim(), mobile = mobile.trim(), address = address.trim(), product = product.trim(), collectionMan = collectionMan.trim())) }) { Text("Save changes") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

fun parseUserDate(value: String): LocalDate? {
    val formats = listOf(DateTimeFormatter.ISO_LOCAL_DATE, DateTimeFormatter.ofPattern("dd-MM-yyyy"), DateTimeFormatter.ofPattern("dd/MM/yyyy"), DateTimeFormatter.ofPattern("d-M-yyyy"), DateTimeFormatter.ofPattern("d/M/yyyy"))
    return formats.firstNotNullOfOrNull { formatter -> runCatching { LocalDate.parse(value.trim(), formatter) }.getOrNull() }
}

@Composable
fun FormField(label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, onValue: (String) -> Unit) {
    OutlinedTextField(value, onValue, label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}

@Composable
fun PaymentDialog(account: Account, onDismiss: () -> Unit, onSave: (Double, String, String) -> Unit) {
    var amount by remember { mutableStateOf("") }
    var receiptDate by remember { mutableStateOf(LocalDate.now().format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))) }
    var note by remember { mutableStateOf("Collection") }
    val value = amount.toDoubleOrNull()
    val parsedReceiptDate = parseUserDate(receiptDate)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Record payment") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Outstanding: ${money.format(account.outstanding)}")
                FormField("Amount received (₹)", amount, KeyboardType.Decimal) { amount = it }
                FormField("Receipt date (DD-MM-YYYY)", receiptDate) { receiptDate = it }
                FormField("Note / receipt reference", note) { note = it }
                Text("Payment is allocated to the oldest unpaid EMI first.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = { Button(enabled = value != null && value > 0 && value <= account.outstanding + .009 && parsedReceiptDate != null, onClick = { onSave(value!!, parsedReceiptDate!!.toString(), note) }) { Text("Save payment") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

fun applyPayment(account: Account, amount: Double, receiptDate: String, note: String): Account =
    rebuildAccountLedger(account.copy(payments = account.payments + Payment(receiptDate, amount, note)))

fun markInstallmentPaid(account: Account, installmentIndex: Int): Account {
    val installment = account.installments.getOrNull(installmentIndex) ?: return account
    if (installment.balance <= .009) return account
    val payment = Payment(LocalDate.now().toString(), installment.balance, "Manually marked EMI ${installmentIndex + 1} as paid", installmentIndex)
    return rebuildAccountLedger(account.copy(payments = account.payments + payment))
}

fun rebuildAccountLedger(account: Account): Account {
    val paid = MutableList(account.installments.size) { 0.0 }
    account.payments.forEach { payment ->
        var remaining = payment.amount.coerceAtLeast(0.0)
        val target = payment.installmentIndex
        if (target != null && target in account.installments.indices) {
            val capacity = (account.installments[target].amount - paid[target]).coerceAtLeast(0.0)
            val allocation = minOf(capacity, remaining)
            paid[target] += allocation
            remaining -= allocation
        } else {
            account.installments.indices.forEach { index ->
                val capacity = (account.installments[index].amount - paid[index]).coerceAtLeast(0.0)
                val allocation = minOf(capacity, remaining)
                paid[index] += allocation
                remaining -= allocation
            }
        }
    }
    return account.copy(installments = account.installments.mapIndexed { index, installment ->
        installment.copy(paid = paid[index].coerceAtMost(installment.amount))
    })
}

@Composable
fun EditPaymentDialog(payment: Payment, onDismiss: () -> Unit, onSave: (Payment) -> Unit, onDelete: () -> Unit) {
    var amount by remember(payment) { mutableStateOf(payment.amount.toString()) }
    var date by remember(payment) { mutableStateOf(payment.date) }
    var note by remember(payment) { mutableStateOf(payment.note) }
    val parsedDate = parseUserDate(date)
    val parsedAmount = amount.toDoubleOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit payment record") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField("Amount received (₹)", amount, KeyboardType.Decimal) { amount = it }
                FormField("Receipt date", date) { date = it }
                FormField("Note / receipt reference", note) { note = it }
                Text("Changing or deleting this receipt recalculates the customer's EMI balances.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        },
        confirmButton = {
            Button(enabled = parsedAmount != null && parsedAmount > 0 && parsedDate != null,
                onClick = { onSave(payment.copy(amount = parsedAmount!!, date = parsedDate!!.toString(), note = note.trim())) }) { Text("Save changes") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

fun exportCsv(context: android.content.Context, accounts: List<Account>) {
    val rows = mutableListOf("Showroom Account ID,App Internal ID,Name,Mobile,Address,Collection Staff,Product,Purchase Date,Purchase Amount,Down Payment,Principal,Total Payable,Collected,Outstanding,Overdue")
    accounts.forEach { a ->
        rows.add(listOf(a.accountId,a.id,a.name,a.mobile,a.address,a.collectionMan,a.product,a.purchaseDate,a.purchase,a.down,a.principal,a.totalDue,a.totalPaid,a.outstanding,a.overdue).joinToString(",") { "\"${it.toString().replace("\"", "\"\"")}\"" })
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
            put("id",a.id); put("accountId",a.accountId); put("name",a.name); put("mobile",a.mobile); put("address",a.address); put("product",a.product)
            put("purchaseDate",a.purchaseDate); put("purchase",a.purchase); put("down",a.down); put("principal",a.principal); put("rate",a.rate); put("months",a.months); put("collectionMan",a.collectionMan); put("notes",a.notes)
            put("installments", JSONArray().apply { a.installments.forEach { put(JSONObject().put("due",it.due).put("amount",it.amount).put("paid",it.paid)) } })
            put("payments", JSONArray().apply { a.payments.forEach { put(JSONObject().put("date",it.date).put("amount",it.amount).put("note",it.note).put("installmentIndex",it.installmentIndex ?: -1)) } })
        })
    }
}

fun loadAccounts(raw: String): List<Account> = runCatching {
    val array = JSONArray(raw)
    (0 until array.length()).mapNotNull { i ->
        runCatching {
            val o = array.getJSONObject(i)
            val purchaseDate = o.optString("purchaseDate").takeIf { it.isNotBlank() } ?: LocalDate.now().toString()
            val inst = o.optJSONArray("installments") ?: JSONArray()
            val payments = o.optJSONArray("payments") ?: JSONArray()
            val purchase = o.optDouble("purchase", 0.0)
            val down = o.optDouble("down", 0.0)
            Account(
                o.optString("id").takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString(),
                o.optString("name").ifBlank { "Unnamed customer" },
                o.optString("mobile"), o.optString("address"), o.optString("product"), purchaseDate,
                purchase, down, o.optDouble("principal", (purchase - down).coerceAtLeast(0.0)),
                o.optDouble("rate", 2.0), o.optInt("months", inst.length().takeIf { it > 0 } ?: 10),
                (0 until inst.length()).mapNotNull { j -> runCatching {
                    inst.getJSONObject(j).let {
                        Installment(it.optString("due").ifBlank { purchaseDate }, it.optDouble("amount", 0.0), it.optDouble("paid", 0.0))
                    }
                }.getOrNull() },
                (0 until payments.length()).mapNotNull { j -> runCatching {
                    payments.getJSONObject(j).let { Payment(it.optString("date"), it.optDouble("amount", 0.0), it.optString("note"), it.optInt("installmentIndex", -1).takeIf { idx -> idx >= 0 }) }
                }.getOrNull() },
                o.optString("collectionMan"), o.optString("accountId"), o.optString("notes")
            )
        }.getOrNull()
    }
}.getOrDefault(emptyList())
