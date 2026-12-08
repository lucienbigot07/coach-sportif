package fr.coachsportif.app.ui.log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import fr.coachsportif.app.data.Repository
import fr.coachsportif.app.data.SaveOutcome
import fr.coachsportif.app.data.remote.AppJson
import fr.coachsportif.app.domain.DONE_KEY_PREFIX
import fr.coachsportif.app.domain.asActivity
import fr.coachsportif.app.domain.CompletedActivity
import fr.coachsportif.app.domain.CompletionPayload
import fr.coachsportif.app.domain.EnduranceIn
import fr.coachsportif.app.domain.ExerciseHistory
import fr.coachsportif.app.domain.ExerciseRef
import fr.coachsportif.app.domain.Fmt
import fr.coachsportif.app.domain.NewVariantIn
import fr.coachsportif.app.domain.VariantRow
import fr.coachsportif.app.domain.PlannedActivity
import fr.coachsportif.app.domain.SetIn
import fr.coachsportif.app.domain.SetOut
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.text.Normalizer
import java.time.Instant

@Serializable
data class SetDraft(
    val isWarmup: Boolean = false,
    val load: String = "",
    val perf: String = "",        // répétitions, PAS ou secondes selon la variante
    val rir: String = "",
    val done: Boolean = false,
)

/** Machine / variante possible pour un exercice (proposées par le coach dans target.alternatives). */
@Serializable
data class VariantOption(val key: String, val label: String, val goal: String? = null)

@Serializable
data class ExDraft(
    val variantKey: String,
    val name: String,
    val equipment: String? = null,
    val loadBasis: String? = null,
    val unit: String = "reps",
    val priority: Boolean = false,
    val refLine: String? = null,
    val targetLine: String? = null,
    val sets: List<SetDraft> = emptyList(),
    val comment: String = "",             // commentaire libre sur l'exercice (sensations, réglage machine…)
    val added: Boolean = false,           // ajouté pendant la séance, hors programme du coach
    val partnerSets: List<SetDraft> = emptyList(), // séries de la partenaire (mode duo), envoyées dans les notes
    val newVariant: NewVariantIn? = null, // machine jamais enregistrée : créée à l'envoi
    val options: List<VariantOption> = emptyList(), // choix barre / machine…, vide si une seule possibilité
)

/** Séances passées sur UNE machine / variante (jamais mélangées entre machines). */
data class VariantStats(val lastDate: String?, val lastSets: List<SetOut>, val allSets: List<SetOut>)

fun SetOut.perf(): Int? = reps ?: steps ?: seconds

/** Vrai si (charge, perf) n'a jamais été égalé ni dépassé sur cette machine. */
fun isRecord(load: Double?, perf: Int, history: List<SetOut>): Boolean {
    if (history.isEmpty()) return false
    val l = load ?: 0.0
    return history.none { h -> val hp = h.perf() ?: return@none false; (h.loadKg ?: 0.0) >= l && hp >= perf }
}

@Serializable
data class EnduranceDraft(
    val distance: String = "",    // km (course) ou m (natation)
    val duration: String = "",    // mm:ss ou h:mm:ss
    val ascent: String = "",
    val avgHr: String = "",
    val maxHr: String = "",
    val effortType: String? = null,
    val surface: String = "",
    val poolLength: String = "",
)

@Serializable
data class LogDraft(
    val activityVersion: Int? = null,     // version de la séance publiée par le coach au moment du brouillon
    val exercises: List<ExDraft> = emptyList(),
    val endurance: EnduranceDraft = EnduranceDraft(),
    val rpe: Int? = null,
    val notes: String = "",
    val startedAtMs: Long = System.currentTimeMillis(),
    val duo: Boolean = false,             // séance faite avec la partenaire : on saisit aussi ses valeurs
    val partnerName: String = "Copine",
    val partnerNotes: String = "",
)

sealed interface LogUi {
    data object Loading : LogUi
    data class Ready(val activity: PlannedActivity, val draft: LogDraft) : LogUi
    data class Missing(val reason: String) : LogUi
}

class LogViewModel(private val repo: Repository, private val date: String, private val sessionKey: String) : ViewModel() {
    val ui = MutableStateFlow<LogUi>(LogUi.Loading)
    val saving = MutableStateFlow(false)
    val outcome = MutableStateFlow<SaveOutcome?>(null)
    /** Vrai quand la séance a été mise à jour par le coach pendant qu'elle était en cours. */
    val coachChanged = MutableStateFlow(false)
    /** Vrai quand on modifie une séance déjà terminée (correction du résultat). */
    val editing = MutableStateFlow(false)
    private var draftKey = sessionKey
    private val json = Json { ignoreUnknownKeys = true }
    /** Catalogue des machines/variantes connues (chargé à la demande pour « Ajouter un exercice »). */
    val catalog = MutableStateFlow<List<VariantRow>?>(null)
    val catalogError = MutableStateFlow<String?>(null)

    /** Historique par machine (pour la comparaison en direct et les records), hors séance en cours de modification. */
    val stats = MutableStateFlow<Map<String, VariantStats>>(emptyMap())
    private var excludeCompletedId: String? = null

    /** Minuteur de repos : heure de fin (ms) ou null. */
    val restEndAt = MutableStateFlow<Long?>(null)
    val restLabel = MutableStateFlow("")

    init {
        viewModelScope.launch {
            // dernière version publiée par le coach (le cache sert seulement hors connexion)
            val fresh = runCatching { repo.refreshDay(date) }.getOrNull()
            val day = fresh ?: repo.observeDay(date).first()?.data
            val a = if (sessionKey.startsWith(DONE_KEY_PREFIX))
                day?.unplannedCompleted?.firstOrNull { DONE_KEY_PREFIX + it.completedActivityId == sessionKey }?.asActivity()
            else day?.activities?.firstOrNull { it.sessionKey == sessionKey }
            if (a == null) { ui.value = LogUi.Missing("Séance introuvable dans le dernier planning synchronisé."); return@launch }
            val res = a.result
            if (a.status == "completed" && res != null) {
                // séance terminée : modification du résultat enregistré (brouillon séparé)
                editing.value = true
                draftKey = "edit:$sessionKey"
                val savedEdit = repo.loadDraft(draftKey)?.let { runCatching { json.decodeFromString(LogDraft.serializer(), it) }.getOrNull() }
                ui.value = LogUi.Ready(a, savedEdit?.takeIf { it.activityVersion == res.version } ?: draftFromResult(a, res))
                excludeCompletedId = res.completedActivityId
                loadStats()
                loadPartnerSession(a)
                return@launch
            }
            val saved = repo.loadDraft(sessionKey)?.let { runCatching { json.decodeFromString(LogDraft.serializer(), it) }.getOrNull() }
            // le coach a modifié la séance depuis le brouillon : on repart de la nouvelle version
            // tant qu'aucune série n'a été cochée (sinon on garde la saisie en cours)
            val draft = when {
                saved == null -> initialDraft(a)
                saved.activityVersion == a.version -> saved
                else -> mergeCoachUpdate(saved, initialDraft(a))
            }
            ui.value = LogUi.Ready(a, draft)
            loadStats(); loadPartnerStats()
            if (saved != null && saved.activityVersion != a.version) {
                coachChanged.value = true
                repo.saveDraft(draftKey, json.encodeToString(LogDraft.serializer(), draft))
            }
        }
    }

    /**
     * Le coach a modifié la séance alors qu'elle était commencée : on part du nouveau programme
     * et on y reporte tout ce que l'utilisateur a déjà saisi (rien n'est perdu).
     * - exercice présent dans les deux : saisie conservée (objectif mis à jour) ;
     * - nouvel exercice du coach : ajouté ;
     * - exercice retiré par le coach : supprimé s'il est vide, gardé s'il contient des séries ;
     * - exercices ajoutés par l'utilisateur : gardés.
     */
    private fun mergeCoachUpdate(saved: LogDraft, fresh: LogDraft): LogDraft {
        fun hasData(e: ExDraft) = e.added || e.comment.isNotBlank() || e.sets.any { it.done || it.perf.isNotBlank() }
        val savedByKey = saved.exercises.associateBy { it.variantKey }
        val freshKeys = fresh.exercises.flatMap { f -> listOf(f.variantKey) + f.options.map { it.key } }.toSet()
        val merged = fresh.exercises.map { f ->
            val s = savedByKey[f.variantKey] ?: f.options.firstNotNullOfOrNull { o -> savedByKey[o.key] }
            if (s == null) f else s.copy(targetLine = if (s.variantKey == f.variantKey) f.targetLine else s.targetLine,
                options = f.options, added = false)
        }
        val leftovers = saved.exercises.filter { it.variantKey !in freshKeys && hasData(it) }
        return fresh.copy(exercises = merged + leftovers, rpe = saved.rpe, notes = saved.notes,
            duo = saved.duo || fresh.duo, partnerNotes = saved.partnerNotes,
            endurance = saved.endurance, startedAtMs = saved.startedAtMs)
    }

    /** Brouillon pré-rempli avec le résultat déjà enregistré, plus les exercices prévus non faits (vides). */
    private fun draftFromResult(a: PlannedActivity, r: CompletedActivity): LogDraft {
        val planned = initialDraft(a)
        val plannedByKey = planned.exercises.associateBy { it.variantKey }
        val plannedKeys = planned.exercises.flatMap { p -> listOf(p.variantKey) + p.options.map { it.key } }.toSet()
        fun perf(s: SetOut) = (s.reps ?: s.steps ?: s.seconds)?.toString() ?: ""
        val done = r.exercises.map { ce ->
            val base = plannedByKey[ce.variantKey]
                ?: planned.exercises.firstOrNull { p -> p.options.any { it.key == ce.variantKey } }
            val unit = when {
                ce.workSets.any { it.steps != null } -> "steps"
                ce.workSets.any { it.seconds != null } -> "seconds"
                else -> base?.unit ?: "reps"
            }
            ExDraft(
                variantKey = ce.variantKey, name = ce.name, equipment = ce.equipmentVariant, loadBasis = ce.loadBasis,
                unit = unit, priority = base?.priority ?: false, refLine = base?.refLine, targetLine = base?.targetLine,
                options = base?.options.orEmpty(), added = ce.variantKey !in plannedKeys,
                comment = ce.workSets.mapNotNull { it.notes }.joinToString(" ; "),
                sets = ce.warmupSets.map { SetDraft(isWarmup = true, load = it.loadKg?.let(Fmt::num) ?: "", perf = perf(it), done = true) } +
                    ce.workSets.map { SetDraft(load = it.loadKg?.let(Fmt::num) ?: "", perf = perf(it), rir = it.rir?.toString() ?: "", done = true) },
            )
        }
        val doneKeys = r.exercises.map { it.variantKey }.toSet()
        val notDone = planned.exercises.filter { p -> p.variantKey !in doneKeys && p.options.none { it.key in doneKeys } }
            .map { it.copy(sets = it.sets.map { s -> s.copy(done = false) }) }
        val e = r.endurance
        val swim = a.sport == "swimming"
        val notes = r.notes.orEmpty().lines()
            .filterNot { it.startsWith("Ajouté hors programme") }.joinToString("\n").trim()
        return LogDraft(
            activityVersion = r.version,
            exercises = done + notDone,
            endurance = EnduranceDraft(
                distance = e?.distanceM?.let { if (swim) Fmt.num(it) else Fmt.num(it / 1000) } ?: "",
                duration = Fmt.duration(e?.durationS) ?: "",
                ascent = e?.ascentM?.toString() ?: "", avgHr = e?.avgHr?.toString() ?: "", maxHr = e?.maxHr?.toString() ?: "",
                effortType = e?.effortType ?: r.actualSessionType, surface = e?.surface ?: "",
                poolLength = e?.poolLengthM?.toString() ?: "",
            ),
            rpe = r.rpe10?.toInt(), notes = notes,
        )
    }

    private fun initialDraft(a: PlannedActivity): LogDraft {
        val refs: List<ExerciseRef> = a.exercises.ifEmpty { a.splitReferences }
        val nSets = (a.target["sets_per_exercise_approx"]?.toString()?.toIntOrNull()) ?: 3
        val alts = a.target["alternatives"] as? JsonObject
        val partner = Fmt.partner(a.target)
        return withDuo(LogDraft(activityVersion = a.version, duo = partner != null,
            partnerName = partner?.label ?: "Copine", exercises = refs.map { e ->
            val ll = e.reference?.lastLogged
            val last = ll?.sets
            val load = e.targetLoadKg ?: last?.firstOrNull()?.loadKg
            ExDraft(
                variantKey = e.variantKey, name = e.name, equipment = e.equipmentVariant, loadBasis = e.loadBasis,
                unit = e.performanceUnit, priority = e.isPriority,
                refLine = ll?.let { "Dernière (${it.date}) : ${Fmt.sets(it.sets, e.loadBasis)}" }
                    ?: Fmt.historical(e.reference?.historicalReference)?.let { "Référence : $it${Fmt.loadBasisLabel(e.loadBasis)}" },
                // objectif fixé par le coach pour CETTE séance, sinon objectif de fond non validé
                targetLine = e.notes?.takeIf { e.targetSets != null }?.let { "🎯 $it" }
                    ?: Fmt.futureTarget(e.reference?.futureTargetNotValidated),
                sets = List(e.targetSets ?: nSets) { SetDraft(load = load?.let { Fmt.num(it) } ?: "") },
            ).let { ex ->
                val extra = (alts?.get(e.variantKey) as? JsonArray)?.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val k = o["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    VariantOption(k, o["label"]?.jsonPrimitive?.contentOrNull ?: k, o["goal"]?.jsonPrimitive?.contentOrNull)
                }.orEmpty()
                if (extra.isEmpty()) ex
                else ex.copy(options = listOf(VariantOption(e.variantKey, e.equipmentVariant?.let { "${e.name} ($it)" } ?: e.name,
                    ex.targetLine)) + extra)
            }
        }))
    }

    /** Mode duo : chaque exercice reçoit autant de lignes partenaire que de séries de travail. */
    private fun withDuo(d: LogDraft): LogDraft = if (!d.duo) d else d.copy(exercises = d.exercises.map { e ->
        if (e.partnerSets.isNotEmpty()) e
        else e.copy(partnerSets = List(e.sets.count { !it.isWarmup }.coerceAtLeast(1)) { SetDraft() })
    })

    fun setDuo(on: Boolean) { edit { d -> withDuo(d.copy(duo = on)) }; if (on) loadPartnerStats() }

    fun editPartnerSet(ex: Int, set: Int, transform: (SetDraft) -> SetDraft) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else e.copy(partnerSets = e.partnerSets.mapIndexed { j, s -> if (j == set) transform(s) else s })
        })
    }

    /** Coche une série de la partenaire ; valeurs vides = reprises de sa série précédente. */
    fun togglePartnerDone(ex: Int, set: Int, checked: Boolean) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else e.copy(partnerSets = e.partnerSets.mapIndexed { j, s ->
                if (j != set) s else if (!checked) s.copy(done = false) else {
                    val before = e.partnerSets.take(j)
                    s.copy(done = true,
                        perf = s.perf.ifBlank { before.lastOrNull { it.perf.isNotBlank() }?.perf ?: "" },
                        load = s.load.ifBlank { before.lastOrNull { it.load.isNotBlank() }?.load ?: "" })
                }
            })
        })
    }

    fun addPartnerSet(ex: Int, warmup: Boolean = false) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e
            else if (warmup) e.copy(partnerSets = listOf(SetDraft(isWarmup = true)) + e.partnerSets)
            else e.copy(partnerSets = e.partnerSets + SetDraft(load = e.partnerSets.lastOrNull { !it.isWarmup }?.load ?: ""))
        })
    }

    fun partnerPayload(d: LogDraft): List<fr.coachsportif.app.domain.PartnerSetIn> {
        if (!d.duo) return emptyList()
        val out = mutableListOf<fr.coachsportif.app.domain.PartnerSetIn>()
        d.exercises.forEachIndexed { i, e ->
            var n = 0; var w = 0
            e.partnerSets.filter { it.done }.forEach { s ->
                val perf = s.perf.trim().toIntOrNull() ?: return@forEach
                out += fr.coachsportif.app.domain.PartnerSetIn(
                    variantKey = e.newVariant?.key ?: e.variantKey, exerciseName = e.name, exercisePosition = i + 1,
                    setIndex = if (s.isWarmup) ++w else ++n, isWarmup = s.isWarmup, loadKg = Fmt.parseDecimal(s.load),
                    reps = perf.takeIf { e.unit == "reps" || e.unit == "round_trips" },
                    steps = perf.takeIf { e.unit == "steps" }, seconds = perf.takeIf { e.unit == "seconds" })
            }
        }
        return out
    }

    /**
     * Séance déjà terminée : on retrouve les séries de la partenaire enregistrées pour cette séance,
     * pour pouvoir les revoir et les corriger (les lignes 👩 des notes sont alors régénérées, sans doublon).
     */
    private fun loadPartnerSession(a: PlannedActivity) = viewModelScope.launch {
        val cur = (ui.value as? LogUi.Ready)?.draft ?: return@launch
        // brouillon local avec de VRAIES valeurs saisies pour elle : on le garde ; sinon (lignes vides ou seulement
        // pré-remplies avec une charge), on recharge ce qui est enregistré en base
        if (cur.exercises.any { e -> e.partnerSets.any { it.perf.isNotBlank() } }) { loadPartnerStats(); return@launch }
        val rows = runCatching { repo.partnerSession(a.date, a.sessionKey, cur.partnerName) }.getOrNull().orEmpty()
        if (rows.isEmpty()) return@launch
        edit { d -> d.copy(duo = true,
            notes = d.notes.lines().filterNot { it.trimStart().startsWith("👩") }.joinToString("\n").trim(),
            exercises = d.exercises.mapIndexed { i, e ->
                val mine = rows.filter { r -> r.variantKey == e.variantKey && (r.exercisePosition == null || r.exercisePosition == i + 1) }
                    .ifEmpty { rows.filter { it.variantKey == e.variantKey } }
                if (mine.isEmpty()) e else e.copy(partnerSets = mine.map { r ->
                    SetDraft(isWarmup = r.isWarmup, load = r.loadKg?.let { Fmt.num(it) } ?: "",
                        perf = (r.reps ?: r.steps ?: r.seconds)?.toString() ?: "", done = true) })
            }) }
        loadPartnerStats()
    }

    /** Dernière performance de la partenaire, par variante (affichée et utilisée pour pré-remplir ses charges). */
    val partnerStats = MutableStateFlow<Map<String, VariantStats>>(emptyMap())

    fun loadPartnerStats() {
        val d = (ui.value as? LogUi.Ready)?.draft ?: return
        if (!d.duo) return
        d.exercises.map { it.variantKey }.distinct().filter { it !in partnerStats.value }.forEach { k ->
            viewModelScope.launch {
                val h = runCatching { repo.partnerHistory(k, d.partnerName) }.getOrNull() ?: return@launch
                val act = (ui.value as? LogUi.Ready)?.activity
                val sessions = h.sessions.filterNot { act != null && it.date == act.date && it.plannedSessionKey == act.sessionKey }
                    .sortedByDescending { it.date }
                partnerStats.value = partnerStats.value + (k to VariantStats(sessions.firstOrNull()?.date,
                    sessions.firstOrNull()?.workSets.orEmpty(), sessions.flatMap { it.workSets }))
                // pré-remplit ses charges vides avec sa dernière charge sur cette machine
                val last = sessions.firstOrNull()?.workSets?.firstOrNull()?.loadKg ?: return@launch
                edit { dd -> dd.copy(exercises = dd.exercises.map { e ->
                    if (e.variantKey != k) e else e.copy(partnerSets = e.partnerSets.map { ps ->
                        if (ps.load.isBlank() && !ps.done) ps.copy(load = Fmt.num(last)) else ps })
                }) }
            }
        }
    }

    /** Résumé des valeurs de la partenaire, ajouté aux notes de la séance (son historique reste séparé du tien). */
    private fun partnerSummary(d: LogDraft): List<String> {
        if (!d.duo) return emptyList()
        val out = mutableListOf<String>()
        d.exercises.forEach { e ->
            val done = e.partnerSets.filter { it.done && it.perf.isNotBlank() && !it.isWarmup }
            if (done.isEmpty()) return@forEach
            val unit = when (e.unit) { "steps" -> " pas"; "seconds" -> " s"; "round_trips" -> " A/R"; else -> "" }
            out += "👩 ${d.partnerName} — ${e.name} : " + done.joinToString(" / ") { s ->
                (Fmt.parseDecimal(s.load)?.let { "${Fmt.num(it)} kg × " } ?: "") + s.perf.trim() + unit }
        }
        d.partnerNotes.trim().takeIf { it.isNotEmpty() }?.let { out += "👩 ${d.partnerName} : $it" }
        return out
    }

    private fun loadStats() {
        val keys = (ui.value as? LogUi.Ready)?.draft?.exercises?.filter { it.newVariant == null }?.map { it.variantKey }?.distinct().orEmpty()
        keys.forEach { k -> viewModelScope.launch { runCatching { repo.exerciseHistory(k) }.getOrNull()?.let { putStats(k, it) } } }
    }

    private fun putStats(key: String, h: ExerciseHistory) {
        val sessions = h.sessions.filter { it.completedActivityId != excludeCompletedId }.sortedByDescending { it.date }
        stats.value = stats.value + (key to VariantStats(
            lastDate = sessions.firstOrNull()?.date,
            lastSets = sessions.firstOrNull()?.workSets.orEmpty(),
            allSets = sessions.flatMap { it.workSets },
        ))
    }

    /** Démarre le repos après une série ; renvoie l'heure de fin (le minuteur système est lancé par l'écran). */
    fun startRest(seconds: Int, label: String): Long {
        val end = System.currentTimeMillis() + seconds * 1000L
        restEndAt.value = end; restLabel.value = label
        return end
    }

    fun shiftRest(deltaS: Int): Long? {
        val cur = restEndAt.value ?: return null
        val end = (cur + deltaS * 1000L).coerceAtLeast(System.currentTimeMillis() + 5_000)
        restEndAt.value = end
        return end
    }

    fun stopRest() { restEndAt.value = null }

    /** Remplit le résultat avec une activité de la montre (Health Connect). Les champs restent modifiables. */
    fun importWatch(w: fr.coachsportif.app.health.WatchSession, swim: Boolean) = edit { d ->
        val e = d.endurance
        d.copy(endurance = e.copy(
            distance = w.distanceM?.let { if (swim) Fmt.num(it) else String.format(java.util.Locale.FRENCH, "%.2f", it / 1000) } ?: e.distance,
            duration = Fmt.duration(w.durationS.toInt()) ?: e.duration,
            avgHr = w.avgHr?.toString() ?: e.avgHr,
            maxHr = w.maxHr?.toString() ?: e.maxHr,
            ascent = w.ascentM?.let { Math.round(it).toString() } ?: e.ascent,
        ), notes = if (d.notes.contains("Importé de la montre")) d.notes
                   else (d.notes + "\nImporté de la montre (${fr.coachsportif.app.health.HealthImport.sourceLabel(w.source)} via Health Connect)").trim())
    }

    fun edit(transform: (LogDraft) -> LogDraft) {
        val cur = ui.value as? LogUi.Ready ?: return
        val next = transform(cur.draft)
        ui.value = cur.copy(draft = next)
        viewModelScope.launch { repo.saveDraft(draftKey, json.encodeToString(LogDraft.serializer(), next)) }
    }

    /** Bascule une série entre travail et échauffement (petit bouton sur le libellé S1 / É1). */
    fun toggleWarmup(ex: Int, set: Int) = editSet(ex, set) { it.copy(isWarmup = !it.isWarmup) }

    fun togglePartnerWarmup(ex: Int, set: Int) = editPartnerSet(ex, set) { it.copy(isWarmup = !it.isWarmup) }

    /** Copie la charge de la ligne précédente de la partenaire. */
    fun copyPreviousPartnerLoad(ex: Int, set: Int) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else {
                val prev = e.partnerSets.take(set).lastOrNull { it.load.isNotBlank() }?.load ?: return@mapIndexed e
                e.copy(partnerSets = e.partnerSets.mapIndexed { j, s -> if (j == set) s.copy(load = prev) else s })
            }
        })
    }

    fun editSet(ex: Int, set: Int, f: (SetDraft) -> SetDraft) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else e.copy(sets = e.sets.mapIndexed { j, s -> if (j == set) f(s) else s })
        })
    }

    /**
     * Coche / décoche une série. Si on coche une série dont les répétitions (ou pas / secondes) sont vides,
     * on reprend celles de la série précédente du même type (travail ou échauffement) ; idem pour la charge.
     */
    fun toggleDone(ex: Int, set: Int, checked: Boolean) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else e.copy(sets = e.sets.mapIndexed { j, s ->
                if (j != set) s
                else if (!checked) s.copy(done = false)
                else {
                    val before = e.sets.take(j).filter { it.isWarmup == s.isWarmup }
                    val perf = s.perf.ifBlank { before.lastOrNull { it.perf.isNotBlank() }?.perf ?: "" }
                    val load = s.load.ifBlank { before.lastOrNull { it.load.isNotBlank() }?.load ?: "" }
                    s.copy(done = true, perf = perf, load = load)
                }
            })
        })
    }

    fun addSet(ex: Int, warmup: Boolean) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else {
                val prev = e.sets.lastOrNull { it.isWarmup == warmup } ?: e.sets.lastOrNull()
                val new = SetDraft(isWarmup = warmup, load = prev?.load ?: "")
                val withMine = if (warmup) e.copy(sets = listOf(new) + e.sets) else e.copy(sets = e.sets + new)
                // mode duo : un échauffement pour toi = un échauffement pour elle aussi
                if (warmup && d.duo) withMine.copy(partnerSets = listOf(SetDraft(isWarmup = true)) + e.partnerSets) else withMine
            }
        })
    }

    fun loadCatalog() = viewModelScope.launch {
        if (catalog.value != null) return@launch
        runCatching { repo.variants() }
            .onSuccess { catalog.value = it; catalogError.value = null }
            .onFailure { catalogError.value = "Liste des machines indisponible hors connexion. Tu peux créer l'exercice à la main." }
    }

    /** Ajoute une machine déjà connue, avec sa dernière référence si le réseau le permet. */
    fun addKnownExercise(v: VariantRow) {
        val ex = ExDraft(variantKey = v.key, name = v.name, equipment = v.equipmentVariant, added = true,
            sets = List(3) { SetDraft() })
        edit { d -> d.copy(exercises = d.exercises + ex) }
        viewModelScope.launch {
            val h = runCatching { repo.exerciseHistory(v.key) }.getOrNull() ?: return@launch
            putStats(v.key, h)
            val ll = h.reference?.lastLogged
            val load = ll?.sets?.firstOrNull()?.loadKg
            edit { d -> d.copy(exercises = d.exercises.map { e ->
                if (e.variantKey != v.key || !e.added) e else e.copy(
                    loadBasis = h.variant.loadBasis, unit = h.variant.performanceUnit,
                    refLine = ll?.let { "Dernière (${it.date}) : ${Fmt.sets(it.sets, h.variant.loadBasis)}" }
                        ?: Fmt.historical(h.reference?.historicalReference)?.let { "Référence : $it" },
                    sets = if (e.sets.none { it.done || it.load.isNotEmpty() }) List(e.sets.size) { SetDraft(load = load?.let { Fmt.num(it) } ?: "") } else e.sets,
                )
            }) }
        }
    }

    /** Crée un exercice sur une machine jamais enregistrée : ses charges ne seront comparées qu'à elle-même. */
    fun addNewExercise(name: String, equipment: String, unit: String, loadBasis: String, split: String?) {
        val slug = Normalizer.normalize("$name $equipment", Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)
        val key = (slug.ifEmpty { "exercice" }) + "_" + System.currentTimeMillis().toString(36).takeLast(4)
        val nv = NewVariantIn(key = key, name = name.trim(), split = split, equipmentVariant = equipment.trim().ifEmpty { null },
            loadBasis = loadBasis, performanceUnit = unit)
        edit { d -> d.copy(exercises = d.exercises + ExDraft(variantKey = key, name = nv.name, equipment = nv.equipmentVariant,
            loadBasis = loadBasis, unit = unit, added = true, newVariant = nv, refLine = "Nouvelle machine : pas encore de référence",
            sets = List(3) { SetDraft() })) }
    }

    /**
     * Change la machine / variante d'un exercice (ex. développé couché barre → machine) :
     * référence, objectif, unité et charges pré-remplies suivent la variante choisie.
     * Les séries déjà saisies sont conservées et seront enregistrées sur la nouvelle variante.
     */
    fun switchVariant(ex: Int, opt: VariantOption) {
        val cur = (ui.value as? LogUi.Ready)?.draft?.exercises?.getOrNull(ex) ?: return
        if (cur.variantKey == opt.key) return
        val goal = opt.goal?.let { if (it.startsWith("🎯")) it else "🎯 $it" }
        edit { d -> d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex) e else e.copy(variantKey = opt.key, name = opt.label, equipment = null, targetLine = goal,
                refLine = "Chargement de la référence…")
        }) }
        viewModelScope.launch {
            val h = runCatching { repo.exerciseHistory(opt.key) }.getOrNull()
            h?.let { putStats(opt.key, it) }
            edit { d -> d.copy(exercises = d.exercises.mapIndexed { i, e ->
                if (i != ex || e.variantKey != opt.key) e
                else if (h == null) e.copy(refLine = "Référence indisponible hors connexion")
                else {
                    val ll = h.reference?.lastLogged
                    val load = ll?.sets?.firstOrNull()?.loadKg ?: Fmt.historicalFirstLoad(h.reference?.historicalReference)
                    val untouched = e.sets.none { it.done || it.perf.isNotEmpty() }
                    e.copy(
                        name = h.variant.name, equipment = h.variant.equipmentVariant, loadBasis = h.variant.loadBasis,
                        unit = h.variant.performanceUnit,
                        refLine = ll?.let { "Dernière (${it.date}) : ${Fmt.sets(it.sets, h.variant.loadBasis)}" }
                            ?: Fmt.historical(h.reference?.historicalReference)?.let { "Référence : $it${Fmt.loadBasisLabel(h.variant.loadBasis)}" }
                            ?: "Pas encore de référence sur cette machine",
                        sets = if (untouched) e.sets.map { s -> s.copy(load = load?.let { Fmt.num(it) } ?: "") } else e.sets,
                    )
                }
            }) }
        }
    }

    /** Seuls les exercices ajoutés pendant la séance peuvent être retirés ; le programme du coach reste intact. */
    fun removeAdded(ex: Int) = edit { d -> d.copy(exercises = d.exercises.filterIndexed { i, e -> !(i == ex && e.added) }) }

    fun editComment(ex: Int, text: String) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e -> if (i == ex) e.copy(comment = text.take(500)) else e })
    }

    /** Copie la charge de la série précédente (geste rapide). */
    fun copyPreviousLoad(ex: Int, set: Int) = edit { d ->
        d.copy(exercises = d.exercises.mapIndexed { i, e ->
            if (i != ex || set == 0) e else e.copy(sets = e.sets.mapIndexed { j, s -> if (j == set) s.copy(load = e.sets[set - 1].load) else s })
        })
    }

    /** Construit le payload : seules les séries cochées ET mesurées sont envoyées ; inconnu = null, jamais 0. */
    fun buildPayload(a: PlannedActivity, d: LogDraft): CompletionPayload {
        val sets = mutableListOf<SetIn>()
        val orphanComments = mutableListOf<String>()
        d.exercises.forEachIndexed { i, e ->
            var work = 0; var warm = 0
            val before = sets.size
            e.sets.filter { it.done }.forEach { s ->
                val perf = s.perf.trim().toIntOrNull() ?: return@forEach
                val idx = if (s.isWarmup) ++warm else ++work
                sets += SetIn(
                    variantKey = e.variantKey, newVariant = e.newVariant, exercisePosition = i + 1, setIndex = idx, isWarmup = s.isWarmup,
                    loadKg = Fmt.parseDecimal(s.load),
                    reps = perf.takeIf { e.unit == "reps" || e.unit == "round_trips" },
                    steps = perf.takeIf { e.unit == "steps" },
                    seconds = perf.takeIf { e.unit == "seconds" },
                    rir = s.rir.trim().toIntOrNull(),
                )
            }
            // le commentaire de l'exercice est rattaché à sa dernière série de travail ;
            // sans série enregistrée, il rejoint les notes de la séance (rien n'est perdu)
            val comment = e.comment.trim()
            if (comment.isNotEmpty()) {
                val lastWork = (sets.size - 1 downTo before).firstOrNull { !sets[it].isWarmup }
                if (lastWork != null) sets[lastWork] = sets[lastWork].copy(notes = comment)
                else orphanComments += "${e.name} : $comment"
            }
        }
        // écart au programme, signalé explicitement au coach
        val addedDone = d.exercises.filter { e -> e.added && e.sets.any { it.done && it.perf.toIntOrNull() != null } }
        val deviation = addedDone.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "Ajouté hors programme : ") { e ->
            e.name + (e.equipment?.let { " ($it)" } ?: "") }
        val en = d.endurance
        val distM = Fmt.parseDecimal(en.distance)?.let { if (a.sport == "swimming") it else it * 1000 }
        val endurance = if (a.sport == "strength") null else EnduranceIn(
            distanceM = distM, durationS = Fmt.parseDuration(en.duration), ascentM = en.ascent.toIntOrNull(),
            avgHr = en.avgHr.toIntOrNull(), maxHr = en.maxHr.toIntOrNull(), effortType = en.effortType,
            surface = en.surface.ifBlank { null }, poolLengthM = en.poolLength.toIntOrNull(),
        ).takeIf { it != EnduranceIn() }
        return CompletionPayload(
            plannedSessionKey = a.sessionKey, date = a.date, sport = a.sport, subtype = a.subtype,
            rpe10 = d.rpe?.toDouble(), actualSessionType = en.effortType,
            notes = (listOfNotNull(d.notes.trim().ifEmpty { null }, deviation) + orphanComments + partnerSummary(d))
                .joinToString("\n").ifBlank { null },
            startedAt = Instant.ofEpochMilli(d.startedAtMs).toString(), endedAt = Instant.now().toString(),
            sets = sets, endurance = endurance,
        )
    }

    fun finish() {
        val cur = ui.value as? LogUi.Ready ?: return
        if (saving.value) return
        saving.value = true
        viewModelScope.launch {
            val label = "${cur.activity.title} du ${cur.activity.date}"
            val res = cur.activity.result
            outcome.value = if (editing.value && res != null) {
                val p = buildPayload(cur.activity, cur.draft)
                if (cur.activity.sport == "strength" && p.sets.none { !it.isWarmup }) {
                    SaveOutcome.Rejected("work_sets_required", "Garde au moins une série de travail cochée.")
                } else {
                    val patch = buildJsonObject {
                        p.rpe10?.let { put("rpe_10", it) }
                        put("notes", p.notes ?: "")
                        p.actualSessionType?.let { put("actual_session_type", it) }
                        if (cur.activity.sport == "strength" || p.sets.isNotEmpty())
                            put("sets", AppJson.encodeToJsonElement(ListSerializer(SetIn.serializer()), p.sets))
                        p.endurance?.let { put("endurance", AppJson.encodeToJsonElement(EnduranceIn.serializer(), it)) }
                    }
                    repo.correct(res.completedActivityId, res.version, patch, "Modifié dans l'application", label, cur.activity.date)
                        .also { if (it is SaveOutcome.Synced) repo.clearDraft(draftKey) }
                }
            } else repo.complete(buildPayload(cur.activity, cur.draft), label)
            // séries de la partenaire : rangées dans SON historique (jamais dans le tien)
            val ps = partnerPayload(cur.draft)
            if (ps.isNotEmpty() && outcome.value !is SaveOutcome.Rejected)
                runCatching { repo.savePartner(cur.activity.date, cur.activity.sessionKey, cur.draft.partnerName, ps, label) }
            saving.value = false
        }
    }

    /** Message prérempli pour le coach : la séance en cours n'est pas encore en base, on la résume ici. */
    fun coachMessage(): String {
        val r = ui.value as? LogUi.Ready ?: return "Question sur ma séance : "
        val a = r.activity; val d = r.draft
        val lines = mutableListOf("Je suis en pleine séance « ${a.title} » du ${Fmt.dayTitle(a.date)} (${a.sessionKey}).")
        val done = d.exercises.mapNotNull { e ->
            val s = e.sets.filter { it.done && !it.isWarmup && it.perf.isNotBlank() }
            if (s.isEmpty() && e.comment.isBlank()) null
            else "- ${e.name}${e.equipment?.let { " ($it)" } ?: ""}${if (e.added) " [ajouté hors programme]" else ""} : " +
                s.joinToString(" / ") { (if (it.load.isNotBlank()) "${it.load} kg × " else "") + it.perf + (if (e.unit == "steps") " pas" else "") } +
                (e.comment.takeIf { it.isNotBlank() }?.let { " — $it" } ?: "")
        }
        if (done.isNotEmpty()) { lines += "Déjà fait (pas encore enregistré) :"; lines += done }
        else if (a.sport == "strength") lines += "Je n'ai encore validé aucune série."
        val left = d.exercises.filter { e -> e.sets.none { it.done } }.map { it.name }
        if (left.isNotEmpty()) lines += "Reste : " + left.joinToString(", ")
        lines += ""
        lines += "Ma question : "
        return lines.joinToString("\n")
    }

    fun workSetsReady(d: LogDraft) = d.exercises.sumOf { e -> e.sets.count { it.done && !it.isWarmup && it.perf.toIntOrNull() != null } }
    fun clearOutcome() = outcome.update { null }
}
