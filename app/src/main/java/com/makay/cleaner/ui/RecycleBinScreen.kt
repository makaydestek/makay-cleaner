package com.makay.cleaner.ui

import com.makay.cleaner.R
import androidx.compose.ui.res.stringResource
import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.makay.cleaner.data.RecycleBinRepository
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecycleBinScreen(
    application: Application,
    onNavigateBack: () -> Unit
) {
    val repo = remember { RecycleBinRepository(application) }
    var items by remember { mutableStateOf<List<RecycleBinRepository.TrashItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
    var confirmEmpty by remember { mutableStateOf(false) }
    var pendingPermanentDelete by remember { mutableStateOf<RecycleBinRepository.TrashItem?>(null) }

    fun refresh() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { repo.listItems() }
            items = list
            loading = false
        }
    }

    // İlk yükleme ve her dönüşte ON_RESUME gözlemcisi tarafından yapılır
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.txt_p_kutusu), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    TvIconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.tvRequestInitialFocus()
                    ) {
                        Text("←", style = MaterialTheme.typography.titleLarge)
                    }
                },
                actions = {
                    if (items.isNotEmpty()) {
                        TextButton(onClick = { confirmEmpty = true }) { Text(stringResource(R.string.txt_bo_alt)) }
                    }
                }
            )
        }
    ) { padding ->
        if (loading) {
            Box(
                Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        } else if (items.isEmpty()) {
            Box(
                Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(R.string.txt_p_kutusu_bo), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Text(
                        "${items.size} öğe · ${formatBytes(items.sumOf { it.sizeBytes })} · 30 gün içinde otomatik silinir",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.txt_cop_kutusu_30_gun_bilgisi),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                items(items, key = { it.id }) { item ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(item.displayName, fontWeight = FontWeight.SemiBold)
                            Text(
                                stringResource(R.string.txt_1_s_2_s_14, item.category, formatBytes(item.sizeBytes)),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                stringResource(R.string.txt_1_s_kalan_2_s_saat, dateFmt.format(Date(item.deletedAt)), repo.hoursRemaining(item)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    scope.launch {
                                        val ok = withContext(Dispatchers.IO) { repo.restore(item.id) }
                                        refresh()
                                        AppNotice.show(if (ok) "Geri yüklendi" else "Geri yükleme başarısız")
                                    }
                                }) { Text(stringResource(R.string.txt_geri_y_kle)) }
                                TextButton(onClick = { pendingPermanentDelete = item }) { Text(stringResource(R.string.txt_kal_c_sil)) }
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmEmpty) {
        AlertDialog(
            onDismissRequest = { confirmEmpty = false },
            title = { Text(stringResource(R.string.txt_p_kutusu_bo_alt_ls_n_m)) },
            text = { Text(stringResource(R.string.txt_bu_i_lem_dosyalar_kal_c_olarak_siler_ve_geri)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmEmpty = false
                    scope.launch {
                        val (saved, count) = withContext(Dispatchers.IO) { repo.emptyBin() }
                        refresh()
                        AppNotice.show(context.getString(R.string.msg_items_permanently_deleted, count, formatBytes(saved)))
                    }
                }) { Text(stringResource(R.string.txt_kal_c_sil)) }
            },
            dismissButton = { TextButton(onClick = { confirmEmpty = false }) { Text(stringResource(R.string.txt_vazge)) } }
        )
    }
    pendingPermanentDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingPermanentDelete = null },
            title = { Text(stringResource(R.string.txt_kal_c_olarak_silinsin_mi)) },
            text = { Text(stringResource(R.string.txt_1_s_geri_al_namayacak_ekilde_silinir, item.displayName)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingPermanentDelete = null
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { repo.purgePermanently(item.id) }
                        refresh()
                        AppNotice.show(if (ok) context.getString(R.string.msg_deleted_permanently) else context.getString(R.string.msg_delete_failed))
                    }
                }) { Text(stringResource(R.string.txt_kal_c_sil)) }
            },
            dismissButton = { TextButton(onClick = { pendingPermanentDelete = null }) { Text(stringResource(R.string.txt_vazge)) } }
        )
    }
}
