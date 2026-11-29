package fr.coachsportif.app.ui.today

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.runtime.remember
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.FilterChip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import fr.coachsportif.app.data.Repository
import fr.coachsportif.app.data.remote.ApiException
import fr.coachsportif.app.data.remote.OfflineException
import fr.coachsportif.app.domain.asActivity
import fr.coachsportif.app.domain.RaceInfo
import fr.coachsportif.app.domain.nextRace
import fr.coachsportif.app.domain.ExerciseRef
import fr.coachsportif.app.domain.Fmt
import fr.coachsportif.app.domain.PlannedActivity
import fr.coachsportif.app.ui.components.CoachLink
import fr.coachsportif.app.ui.components.InfoBox
import fr.coachsportif.app.ui.components.CoachText
import fr.coachsportif.app.ui.components.LaneCard
import fr.coachsportif.app.ui.components.ResultSummary
import fr.coachsportif.app.ui.components.ScreenHeader
import fr.coachsportif.app.ui.components.SectionCard
import fr.coachsportif.app.ui.components.SegmentBar
import fr.coachsportif.app.ui.components.SportBadge
import fr.coachsportif.app.ui.components.StatusChip
import fr.coachsportif.app.ui.components.SyncLine
import fr.coachsportif.app.ui.components.repoViewModel
import fr.coachsportif.app.ui.theme.Amber
import fr.coachsportif.app.ui.theme.LocalExtra
import fr.coachsportif.app.ui.theme.sportStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class DayViewModel(private val repo: Repository, val date: String) : ViewModel() {
    val day = repo.observeDay(date)
    val outbox = repo.outbox
    val error = MutableStateFlow<String?>(null)
    val refreshing = MutableStateFlow(false)

    val message = MutableStateFlow<String?>(null)
    val race = MutableStateFlow<RaceInfo?>(null)

    fun skip(a: PlannedActivity, reason: String) = viewModelScope.launch {
        val r = repo.skip(a.sessionKey, a.version, a.date, reason, "${a.title} (pas fait)")
        message.value = when (r) {
            is fr.coachsportif.app.data.SaveOutcome.Synced -> "« ${a.title} » marquée comme pas faite. Le coach le verra."
            fr.coachsportif.app.data.SaveOutcome.Queued -> "Enregistré sur le téléphone, envoi dès que le réseau revient."
            is fr.coachsportif.app.data.SaveOutcome.Rejected -> "Refusé par le serveur (${r.code}). Rafraîchis puis réessaie."
        }
    }

    fun refresh() = viewModelScope.launch {
        refreshing.value = true
        runCatching { repo.flush(); repo.refreshDay(date) }
            .onSuccess { error.value = null }
            .onFailure { error.value = describe(it) }
        refreshing.value = false
        runCatching {
            val d = java.time.LocalDate.parse(date)
            val m = Fmt.mondayOf(d)
            race.value = nextRace((0L..3L).mapNotNull { repo.weekPlan(m.plusWeeks(it).toString()) }, d)
        }
    }
}

fun describe(t: Throwable): String = when (t) {
    is OfflineException -> "pas de réseau"
    is ApiException -> if (t.status == 401) "session expirée, reconnecte-toi" else t.code
    else -> t.message ?: "erreur inconnue"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodayScreen(date: String = Fmt.today().toString(), onStart: (PlannedActivity) -> Unit) {
    val vm = repoViewModel(key = "day-$date") { DayViewModel(it, date) }
    val cached by vm.day.collectAsState(initial = null)
    val outbox by vm.outbox.collectAsState(initial = emptyList())
    val error by vm.error.collectAsState()
    val refreshing by vm.refreshing.collectAsState()
    val message by vm.message.collectAsState()
    val race by vm.race.collectAsState()
    val ctx = LocalContext.current
    LaunchedEffect(date) { vm.refresh() }

    val plan = cached?.data
    val acts = plan?.activities.orEmpty().filter { it.status !in listOf("cancelled", "skipped") }

    PullToRefreshBox(isRefreshing = refreshing, onRefresh = { vm.refresh() }, modifier = Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                ScreenHeader(kicker = "Aujourd'hui", title = Fmt.dayTitle(date))
                Column(Modifier.padding(horizontal = 20.dp)) {
                    if (acts.isNotEmpty()) {
                        val done = acts.count { it.status == "completed" }
                        Text(
                            when (done) {
                                0 -> "${acts.size} séance(s) au programme"
                                acts.size -> "Tout est fait. Bonne récupération."
                                else -> "$done sur ${acts.size} faite(s)"
                            },
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(8.dp))
                        SegmentBar(acts.map { sportStyle(it.sport, it.subtype).color to (it.status == "completed") })
                        Spacer(Modifier.height(12.dp))
                    }
                    SyncLine(cached?.fetchedAtMs, cached?.planVersion, error, outbox)
                    message?.let { Spacer(Modifier.height(6.dp)); fr.coachsportif.app.ui.components.Banner(MaterialTheme.colorScheme.primary, it) }
                    Spacer(Modifier.height(8.dp))
                }
            }
            race?.let { r -> item { RaceCard(r) } }
            if (plan == null) {
                item { SectionCard { Text(if (error != null) "Aucune donnée sur ce téléphone pour l'instant. Glisse vers le bas quand tu as du réseau." else "Chargement…") } }
            } else if (plan.activities.isEmpty() && plan.unplannedCompleted.isEmpty()) {
                item {
                    SectionCard {
                        Text("Aucune séance publiée pour aujourd'hui", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(4.dp))
                        Text("Valide ton programme avec ton coach dans Claude : il apparaîtra ici.",
                            style = MaterialTheme.typography.bodyMedium, color = LocalExtra.current.muted)
                    }
                }
            }
            items(plan?.activities.orEmpty(), key = { it.sessionKey }) { a -> ActivityCard(a, onStart, onSkip = { r -> vm.skip(a, r) }) }
            items(plan?.unplannedCompleted.orEmpty(), key = { it.completedActivityId }) { r ->
                val st = sportStyle(r.sport, r.subtype)
                LaneCard(st.color) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SportBadge(st); Spacer(Modifier.width(12.dp))
                        Text("Séance hors programme", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        StatusChip("completed")
                    }
                    ResultSummary(r)
                    OutlinedButton(onClick = { onStart(r.asActivity()) }, modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                        shape = RoundedCornerShape(14.dp)) { Text("Modifier") }
                }
            }
            item {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    TextButton(onClick = { CoachLink.open(ctx, coachDayMessage(plan, date)) }) {
                        Text("Parler du programme avec le coach")
                    }
                    Text("S'ouvre dans l'appli. Retour pour revenir ici. Active le connecteur Coach Sportif dans la conversation.",
                        style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                        modifier = Modifier.padding(horizontal = 12.dp))
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
fun ActivityCard(a: PlannedActivity, onStart: (PlannedActivity) -> Unit, onSkip: ((String) -> Unit)? = null) {
    var expanded by rememberSaveable(a.sessionKey) { mutableStateOf(false) }
    var skipping by remember { mutableStateOf(false) }
    val st = sportStyle(a.sport, a.subtype)
    val muted = LocalExtra.current.muted
    LaneCard(st.color, dimmed = a.status in listOf("cancelled", "skipped")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SportBadge(st)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(a.title, style = MaterialTheme.typography.titleLarge)
                val sub = listOfNotNull(
                    Fmt.splitLabel(a.subtype)?.takeIf { a.sport == "strength" && it != a.title },
                    a.confirmedTimeLocal?.let { "à $it" } ?: a.provisionalTimeLocal?.let { "vers $it, non confirmé" },
                )
                if (sub.isNotEmpty()) Text(sub.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            Spacer(Modifier.width(8.dp))
            StatusChip(a.status)
        }

        val consignes = Fmt.target(a.target)
        if (a.result == null && consignes.isNotEmpty()) {
            Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                consignes.forEach { c ->
                    val (k, v) = c.split(" : ", limit = 2).let { if (it.size == 2) it[0] to it[1] else "" to it[0] }
                    Row {
                        if (k.isNotEmpty()) Text(k, style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.width(110.dp))
                        Text(v, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        a.notes?.let { CoachText(it, MaterialTheme.typography.bodySmall, muted, Modifier.padding(top = 8.dp)) }
        val partner = Fmt.partner(a.target)
        partner?.let { p -> fr.coachsportif.app.ui.components.PartnerNote(p.label, p.general, Modifier.padding(top = 8.dp)) }
        a.lastChange?.takeIf { it.actor != "android_app" }?.let {
            Text("Modifié par le coach" + (it.reason?.let { r -> " : $r" } ?: ""), style = MaterialTheme.typography.bodySmall,
                color = Amber, modifier = Modifier.padding(top = 8.dp))
        }
        a.result?.let { ResultSummary(it) }

        AnimatedVisibility(expanded) {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val refs = a.exercises.ifEmpty { a.splitReferences }
                if (a.exercises.isEmpty() && refs.isNotEmpty())
                    Text("Le coach n'a pas détaillé les exercices. Voici tes références ${Fmt.splitLabel(a.subtype)} :",
                        style = MaterialTheme.typography.bodySmall, color = muted)
                refs.forEach { r ->
                    ReferenceLine(r)
                    partner?.byVariant?.get(r.variantKey)?.let { fr.coachsportif.app.ui.components.PartnerNote(partner.label, listOf(it)) }
                }
                Text("Version ${a.version} du coach", style = MaterialTheme.typography.labelSmall, color = muted)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (a.status == "completed" && a.result != null)
                OutlinedButton(onClick = { onStart(a) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Text("Modifier")
                }
            if (a.status in listOf("planned", "pending_confirmation", "in_progress"))
                Button(onClick = { onStart(a) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Text(if (a.status == "pending_confirmation") "J'y suis allé" else "Commencer")
                }
            if (a.status in listOf("skipped", "cancelled"))
                OutlinedButton(onClick = { onStart(a) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Text("Finalement fait")
                }
            OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                Text(if (expanded) "Masquer" else "Détails")
            }
        }
        if (onSkip != null && a.status in listOf("planned", "pending_confirmation"))
            TextButton(onClick = { skipping = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(if (a.status == "pending_confirmation") "Je n'y vais pas" else "Pas fait / pas dispo", color = muted)
            }
    }
    if (skipping && onSkip != null) SkipDialog(a.title, onDismiss = { skipping = false }) { reason -> skipping = false; onSkip(reason) }
}

@Composable
private fun SkipDialog(title: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val reasons = listOf("Pas disponible", "Fatigue", "Douleur ou gêne", "Séance annulée", "Météo", "Autre")
    var picked by remember { mutableStateOf<String?>(null) }
    var comment by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("« $title » pas faite") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Pourquoi ? Le coach en tiendra compte pour la suite.", style = MaterialTheme.typography.bodyMedium)
                reasons.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { r -> FilterChip(selected = picked == r, onClick = { picked = r }, label = { Text(r) }) }
                    }
                }
                OutlinedTextField(comment, { comment = it.take(300) }, Modifier.fillMaxWidth(),
                    placeholder = { Text("Précision (facultatif)") }, shape = RoundedCornerShape(12.dp), maxLines = 3)
            }
        },
        confirmButton = {
            Button(enabled = picked != null, onClick = {
                onConfirm(picked!! + (comment.trim().takeIf { it.isNotEmpty() }?.let { " — $it" } ?: ""))
            }) { Text("Confirmer") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}

@Composable
fun ReferenceLine(e: ExerciseRef) {
    val muted = LocalExtra.current.muted
    InfoBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (e.isPriority) "🔴 " else "") + e.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        }
        e.equipmentVariant?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        e.reference?.lastLogged?.let {
            Text("Dernière fois (${it.date}) : ${Fmt.sets(it.sets, e.loadBasis)}", style = MaterialTheme.typography.labelMedium)
        } ?: Fmt.historical(e.reference?.historicalReference)?.let {
            Text("Référence : $it${Fmt.loadBasisLabel(e.loadBasis)}", style = MaterialTheme.typography.labelMedium)
        }
        if (e.targetSets != null && e.notes != null)
            CoachText("🎯 ${e.notes}", MaterialTheme.typography.labelMedium, MaterialTheme.colorScheme.primary)
        else if (e.targetSets != null) Text(
            ("🎯 ${e.targetSets} × ${e.targetReps ?: e.targetSteps?.let { "$it pas" } ?: e.targetSeconds?.let { "$it s" } ?: "?"}" +
                (e.targetLoadKg?.let { " à ${Fmt.num(it)} kg" } ?: "") + (e.rirMin?.let { ", RIR $it–${e.rirMax ?: it}" } ?: "")),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        else Fmt.futureTarget(e.reference?.futureTargetNotValidated)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
    }
}


/** Message d'ouverture : le coach sait de quel jour on parle et va relire la base. */
private fun coachDayMessage(plan: fr.coachsportif.app.domain.DayPlan?, date: String): String {
    val acts = plan?.activities.orEmpty()
    val lines = mutableListOf("Programme du ${Fmt.dayTitle(date)} (relis-le avec le connecteur Coach Sportif) :")
    acts.forEach { a -> lines += "- ${a.title} : ${Fmt.statusLabel(a.status)}" }
    if (acts.isEmpty()) lines += "- aucune séance publiée"
    lines += ""
    lines += "Ma question : "
    return lines.joinToString("\n")
}


/** Compte à rebours jusqu'à la prochaine course, avec le plan d'allure publié par le coach. */
@Composable
private fun RaceCard(r: RaceInfo) {
    val st = sportStyle("running")
    val muted = LocalExtra.current.muted
    LaneCard(st.color) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("🏁 ${r.name}", style = MaterialTheme.typography.titleMedium)
                Text(listOfNotNull(Fmt.dayTitle(r.date), r.distanceM?.let { Fmt.km(it.toDouble()) }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = muted)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(when (r.daysLeft) { 0L -> "Jour J"; else -> "J-${r.daysLeft}" },
                    style = fr.coachsportif.app.ui.theme.NumberLarge, color = st.color)
                if (r.daysLeft > 0) Text(if (r.daysLeft == 1L) "c'est demain" else "dans ${r.daysLeft} jours",
                    style = MaterialTheme.typography.labelSmall, color = muted)
            }
        }
        r.activity?.let { a ->
            val lines = Fmt.target(a.target).filterNot { it.startsWith("Distance") }
            if (lines.isNotEmpty() || a.notes != null) InfoBox(Modifier.padding(top = 10.dp)) {
                lines.forEach { Text(it, style = MaterialTheme.typography.labelMedium) }
                a.notes?.let { CoachText(it, MaterialTheme.typography.bodySmall, muted) }
            }
        }
    }
}
