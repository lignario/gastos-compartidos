package com.gastos.compartidos.data

import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import java.security.SecureRandom
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

enum class PersonRemovalResult {
    REMOVED,
    NOT_ADMIN,
    NOT_FOUND,
    LINKED_ACCOUNT,
    HAS_HISTORY,
    ERROR,
}

object GroupRepository {

    private val db: FirebaseFirestore get() = FirebaseFirestore.getInstance()
    private val groups get() = db.collection("groups")

    /** Grupos de los que el usuario es miembro, en tiempo real. */
    fun observeGroups(uid: String): Flow<List<Group>> = callbackFlow {
        val registration = groups
            .whereArrayContains("memberIds", uid)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents
                    ?.mapNotNull { it.toObject(Group::class.java)?.copy(id = it.id) }
                    ?.sortedByDescending { it.createdAt }
                    ?: emptyList()
                trySend(list)
            }
        awaitClose { registration.remove() }
    }

    fun observeGroup(groupId: String): Flow<Group?> = callbackFlow {
        val registration = groups.document(groupId).addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            trySend(snapshot?.toObject(Group::class.java)?.copy(id = snapshot.id))
        }
        awaitClose { registration.remove() }
    }

    /**
     * Crea un grupo. El creador queda como persona ya vinculada a su cuenta;
     * el resto de nombres se crean como personas sin cuenta (reclamables).
     */
    suspend fun createGroup(
        name: String,
        currency: String,
        uid: String,
        userName: String,
        otherPeople: List<String> = emptyList(),
        type: String = GroupType.EXPENSES,
    ): String {
        val creatorMemberId = newMemberId()
        val memberNames = mutableMapOf(creatorMemberId to userName)
        for (person in otherPeople.map { it.trim() }.filter { it.isNotBlank() }) {
            memberNames[newMemberId()] = person
        }
        val doc = groups.document()
        val code = generateInviteCode()
        db.runTransaction { transaction ->
            val invitation = db.collection("invitations").document(code)
            check(!transaction.get(invitation).exists()) { "Invitation collision. Please retry." }
            transaction.set(doc,
            mapOf(
                "name" to name.trim(),
                "inviteCode" to code,
                "type" to type,
                "memberNames" to memberNames,
                "memberClaims" to mapOf(creatorMemberId to uid),
                "memberIds" to listOf(uid),
                "creatorUid" to uid,
                "defaultCurrency" to currency,
                "createdAt" to Timestamp.now(),
            )
            )
            transaction.set(invitation, mapOf("groupId" to doc.id))
        }.await()
        return doc.id
    }

    /** Busca un grupo por código de invitación (para el flujo de unirse). */
    suspend fun findGroupByCode(inviteCode: String): Group? {
        val code = inviteCode.trim().uppercase()
        if (!code.matches(Regex("[A-Z2-9]{6,32}"))) return null
        val uid = AuthRepository.currentUser?.uid ?: return null
        val invitation = db.collection("invitations").document(code).get(Source.SERVER).await()
        val groupId = invitation.getString("groupId") ?: return null
        db.collection("users").document(uid).collection("groupAccess").document(groupId)
            .set(mapOf("code" to code)).await()
        val doc = groups.document(groupId).get(Source.SERVER).await()
        return doc.toObject(Group::class.java)?.copy(id = doc.id)
    }

    /** Agrega una persona (solo nombre, sin cuenta) al grupo. */
    suspend fun addPerson(groupId: String, name: String): String {
        val memberId = newMemberId()
        groups.document(groupId)
            .update("memberNames.$memberId", name.trim())
            .await()
        return memberId
    }

    /** Cambia el nombre del grupo. */
    suspend fun renameGroup(groupId: String, name: String) {
        groups.document(groupId).update("name", name.trim()).await()
    }

    /**
     * Elimina un grupo con sus movimientos, actividades, notas y denuncias.
     * Firestore no borra subcolecciones en cascada, así que se limpian en lotes
     * antes de borrar el documento.
     */
    suspend fun deleteGroup(groupId: String) {
        val ref = groups.document(groupId)
        for (sub in listOf("entries", "tasks", "notes", "reports")) {
            while (true) {
                val docs = ref.collection(sub).limit(200).get().await()
                if (docs.isEmpty) break
                val batch = db.batch()
                docs.documents.forEach { batch.delete(it.reference) }
                batch.commit().await()
                if (docs.size() < 200) break
            }
        }
        ref.delete().await()
    }

    /** Cambia el nombre y la moneda por defecto del grupo. */
    suspend fun updateGroupSettings(groupId: String, name: String, defaultCurrency: String) {
        groups.document(groupId).update(
            mapOf(
                "name" to name.trim(),
                "defaultCurrency" to defaultCurrency,
            )
        ).await()
    }

    /** Cambia el nombre de una persona del grupo. */
    suspend fun renamePerson(groupId: String, memberId: String, name: String) {
        groups.document(groupId).update("memberNames.$memberId", name.trim()).await()
    }

    /** Quita una persona invitada solo si ninguna colección conserva referencias a ella. */
    suspend fun removePerson(groupId: String, memberId: String): PersonRemovalResult {
        val uid = AuthRepository.currentUser?.uid ?: return PersonRemovalResult.NOT_ADMIN
        val ref = groups.document(groupId)
        val group = ref.get(Source.SERVER).await().toObject(Group::class.java)
            ?: return PersonRemovalResult.NOT_FOUND
        if (!group.isAdmin(uid)) return PersonRemovalResult.NOT_ADMIN
        if (memberId !in group.memberNames) return PersonRemovalResult.NOT_FOUND
        if (memberId in group.memberClaims) return PersonRemovalResult.LINKED_ACCOUNT
        if (memberId in group.blockedMemberIds) return PersonRemovalResult.HAS_HISTORY

        // Consultas al servidor: una lectura incompleta u offline nunca debe autorizar el borrado.
        val references = listOf(
            ref.collection("entries").whereEqualTo("paidBy", memberId),
            ref.collection("entries").whereEqualTo("paidTo", memberId),
            ref.collection("entries").whereArrayContains("participants", memberId),
            ref.collection("tasks").whereEqualTo("memberId", memberId),
            ref.collection("notes").whereEqualTo("createdBy", memberId),
            ref.collection("reports").whereEqualTo("reporterMemberId", memberId),
            ref.collection("reports").whereEqualTo("targetMemberId", memberId),
        )
        for (query in references) {
            if (!query.limit(1).get(Source.SERVER).await().isEmpty) {
                return PersonRemovalResult.HAS_HISTORY
            }
        }

        db.runTransaction { transaction ->
            val current = transaction.get(ref).toObject(Group::class.java)
                ?: error("Group unavailable")
            check(current.isAdmin(uid) && memberId in current.memberNames
                && memberId !in current.memberClaims && memberId !in current.blockedMemberIds) {
                "Person is no longer eligible for removal."
            }
            transaction.update(ref, "memberNames.$memberId", FieldValue.delete())
        }.await()
        return PersonRemovalResult.REMOVED
    }

    /** Vincula la cuenta [uid] a una persona existente del grupo ("soy Inés"). */
    suspend fun claimMember(groupId: String, memberId: String, uid: String) {
        db.runTransaction { transaction ->
            val ref = groups.document(groupId)
            val group = transaction.get(ref).toObject(Group::class.java) ?: error("Group unavailable")
            check(uid !in group.blockedUserIds && memberId !in group.blockedMemberIds) {
                "This account or person is blocked in this group."
            }
            check(memberId in group.memberNames && memberId !in group.memberClaims) { "This person is already linked to an account." }
            transaction.update(ref,
            mapOf(
                "memberClaims.$memberId" to uid,
                "memberIds" to FieldValue.arrayUnion(uid),
                "lastJoinedMemberId" to memberId,
            )
            )
        }.await()
    }

    /** Se une al grupo como una persona nueva ya vinculada a su cuenta. */
    suspend fun joinAsNewPerson(groupId: String, name: String, uid: String) {
        val memberId = newMemberId()
        db.runTransaction { transaction ->
            val ref = groups.document(groupId)
            val group = transaction.get(ref).toObject(Group::class.java) ?: error("Group unavailable")
            check(uid !in group.blockedUserIds) { "This account is blocked in this group." }
            transaction.update(ref, mapOf(
                "memberNames.$memberId" to name.trim(),
                "memberClaims.$memberId" to uid,
                "memberIds" to FieldValue.arrayUnion(uid),
                "lastJoinedMemberId" to memberId,
            ))
        }.await()
    }

    /** Movimientos del grupo (gastos y pagos), más recientes primero. */
    fun observeEntries(groupId: String): Flow<List<Entry>> = callbackFlow {
        val registration = groups.document(groupId).collection("entries")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents
                    ?.mapNotNull { it.toObject(Entry::class.java)?.copy(id = it.id) }
                    ?: emptyList()
                trySend(list)
            }
        awaitClose { registration.remove() }
    }

    /** Lee un movimiento concreto (para precargar la pantalla de edición). */
    suspend fun getEntry(groupId: String, entryId: String): Entry? {
        val doc = groups.document(groupId).collection("entries").document(entryId).get().await()
        return doc.toObject(Entry::class.java)?.copy(id = doc.id)
    }

    suspend fun addExpense(
        groupId: String,
        description: String,
        amount: Double,
        currency: String,
        paidBy: String,
        participants: List<String>,
        splitType: String = SplitType.EQUAL,
        shares: Map<String, Double> = emptyMap(),
        date: Timestamp = Timestamp.now(),
    ) {
        groups.document(groupId).collection("entries").add(
            mapOf(
                "type" to EntryType.EXPENSE,
                "description" to description.trim(),
                "amount" to amount,
                "currency" to currency,
                "paidBy" to paidBy,
                "participants" to participants,
                "splitType" to splitType,
                "shares" to shares,
                "createdAt" to date,
            )
        ).await()
    }

    suspend fun addPayment(
        groupId: String,
        amount: Double,
        currency: String,
        paidBy: String,
        paidTo: String,
    ) {
        groups.document(groupId).collection("entries").add(
            mapOf(
                "type" to EntryType.PAYMENT,
                "description" to "Pago",
                "amount" to amount,
                "currency" to currency,
                "paidBy" to paidBy,
                "paidTo" to paidTo,
                "createdAt" to Timestamp.now(),
            )
        ).await()
    }

    /** Edita un gasto existente; los saldos se recalculan solos al cambiar los datos. */
    suspend fun updateExpense(
        groupId: String,
        entryId: String,
        description: String,
        amount: Double,
        currency: String,
        paidBy: String,
        participants: List<String>,
        splitType: String,
        shares: Map<String, Double>,
        date: Timestamp,
    ) {
        groups.document(groupId).collection("entries").document(entryId).update(
            mapOf(
                "description" to description.trim(),
                "amount" to amount,
                "currency" to currency,
                "paidBy" to paidBy,
                "participants" to participants,
                "splitType" to splitType,
                "shares" to shares,
                "createdAt" to date,
            )
        ).await()
    }

    /** Edita un pago existente. */
    suspend fun updatePayment(
        groupId: String,
        entryId: String,
        amount: Double,
        currency: String,
        paidBy: String,
        paidTo: String,
    ) {
        groups.document(groupId).collection("entries").document(entryId).update(
            mapOf(
                "amount" to amount,
                "currency" to currency,
                "paidBy" to paidBy,
                "paidTo" to paidTo,
            )
        ).await()
    }

    suspend fun deleteEntry(groupId: String, entryId: String) {
        groups.document(groupId).collection("entries").document(entryId).delete().await()
    }

    /** Reinstala el mismo documento para que saldos, reparto y fecha vuelvan intactos. */
    suspend fun restoreEntry(groupId: String, entry: Entry) {
        groups.document(groupId).collection("entries").document(entry.id).set(
            mapOf(
                "type" to entry.type,
                "description" to entry.description,
                "amount" to entry.amount,
                "currency" to entry.currency,
                "paidBy" to entry.paidBy,
                "participants" to entry.participants,
                "splitType" to entry.splitType,
                "shares" to entry.shares,
                "paidTo" to entry.paidTo,
                "createdAt" to entry.createdAt,
                "moderationHidden" to entry.moderationHidden,
            )
        ).await()
    }

    fun observeReports(groupId: String): Flow<List<ModerationReport>> = callbackFlow {
        val registration = groups.document(groupId).collection("reports")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val reports = snapshot?.documents
                    ?.mapNotNull { it.toObject(ModerationReport::class.java)?.copy(id = it.id) }
                    ?: emptyList()
                trySend(reports)
            }
        awaitClose { registration.remove() }
    }

    suspend fun submitReport(
        groupId: String,
        reporterMemberId: String,
        targetCollection: String,
        targetId: String,
        targetLabel: String,
        reason: String,
        details: String,
    ) {
        require(targetCollection in setOf("entries", "notes", "tasks", "members"))
        groups.document(groupId).collection("reports").add(
            mapOf(
                "reporterMemberId" to reporterMemberId,
                "targetCollection" to targetCollection,
                "targetId" to targetId,
                "targetMemberId" to if (targetCollection == "members") targetId else "",
                "targetLabel" to targetLabel.take(200),
                "reason" to reason.take(100),
                "details" to details.trim().take(500),
                "status" to ReportStatus.OPEN,
                "resolution" to "",
                "createdAt" to FieldValue.serverTimestamp(),
                "resolvedAt" to null,
            )
        ).await()
    }

    suspend fun dismissReport(groupId: String, reportId: String) {
        updateReportResolution(groupId, reportId, "DISMISSED")
    }

    suspend fun hideReportedContent(groupId: String, report: ModerationReport) {
        require(report.targetCollection in setOf("entries", "notes", "tasks"))
        val groupRef = groups.document(groupId)
        val reportRef = groupRef.collection("reports").document(report.id)
        val targetRef = groupRef.collection(report.targetCollection).document(report.targetId)
        val uid = AuthRepository.currentUser?.uid ?: error("Sign in required")
        db.runTransaction { transaction ->
            val group = transaction.get(groupRef).toObject(Group::class.java) ?: error("Group unavailable")
            check(group.isAdmin(uid)) { "Only this group's creator can moderate reports." }
            val currentReport = transaction.get(reportRef).toObject(ModerationReport::class.java)
                ?: error("Report unavailable")
            check(currentReport.status == ReportStatus.OPEN) { "This report has already been reviewed." }
            check(transaction.get(targetRef).exists()) { "Reported content no longer exists." }
            transaction.update(
                targetRef,
                mapOf(
                    "moderationHidden" to true,
                    "moderatedBy" to uid,
                    "moderatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            transaction.update(
                reportRef,
                mapOf(
                    "status" to ReportStatus.ACTIONED,
                    "resolution" to "HIDDEN",
                    "resolvedAt" to FieldValue.serverTimestamp(),
                ),
            )
        }.await()
    }

    suspend fun blockReportedMember(groupId: String, report: ModerationReport) {
        require(report.targetCollection == "members" && report.targetMemberId.isNotBlank())
        val groupRef = groups.document(groupId)
        val reportRef = groupRef.collection("reports").document(report.id)
        val uid = AuthRepository.currentUser?.uid ?: error("Sign in required")
        db.runTransaction { transaction ->
            val snapshot = transaction.get(groupRef)
            val group = snapshot.toObject(Group::class.java) ?: error("Group unavailable")
            check(group.isAdmin(uid)) { "Only this group's creator can moderate reports." }
            val targetMemberId = report.targetMemberId
            check(targetMemberId in group.memberNames) { "Person not found in this group." }
            val targetUid = group.memberClaims[targetMemberId]
            check(targetUid != uid) { "The group creator cannot be blocked." }
            val currentReport = transaction.get(reportRef).toObject(ModerationReport::class.java)
                ?: error("Report unavailable")
            check(currentReport.status == ReportStatus.OPEN) { "This report has already been reviewed." }

            val updatedBlockedMembers = (group.blockedMemberIds + targetMemberId).distinct()
            val updatedBlockedUsers = targetUid?.let { (group.blockedUserIds + it).distinct() }
                ?: group.blockedUserIds
            val updatedMembers = targetUid?.let { group.memberIds - it } ?: group.memberIds
            transaction.update(
                groupRef,
                mapOf(
                    "blockedMemberIds" to updatedBlockedMembers,
                    "blockedUserIds" to updatedBlockedUsers,
                    "memberIds" to updatedMembers,
                ),
            )
            transaction.update(
                reportRef,
                mapOf(
                    "status" to ReportStatus.ACTIONED,
                    "resolution" to "BLOCKED",
                    "resolvedAt" to FieldValue.serverTimestamp(),
                ),
            )
        }.await()
    }

    suspend fun unblockMember(groupId: String, memberId: String) {
        val groupRef = groups.document(groupId)
        val uid = AuthRepository.currentUser?.uid ?: error("Sign in required")
        db.runTransaction { transaction ->
            val snapshot = transaction.get(groupRef)
            val group = snapshot.toObject(Group::class.java) ?: error("Group unavailable")
            check(group.isAdmin(uid)) { "Only this group's creator can manage blocked members." }
            check(memberId in group.blockedMemberIds) { "Person is not blocked." }
            val targetUid = group.memberClaims[memberId]
            val updatedBlockedUsers = targetUid?.let { group.blockedUserIds - it } ?: group.blockedUserIds
            val updatedMembers = targetUid?.let { (group.memberIds + it).distinct() } ?: group.memberIds
            transaction.update(
                groupRef,
                mapOf(
                    "blockedMemberIds" to (group.blockedMemberIds - memberId),
                    "blockedUserIds" to updatedBlockedUsers,
                    "memberIds" to updatedMembers,
                ),
            )
        }.await()
    }

    private suspend fun updateReportResolution(groupId: String, reportId: String, resolution: String) {
        val groupRef = groups.document(groupId)
        val reportRef = groupRef.collection("reports").document(reportId)
        val uid = AuthRepository.currentUser?.uid ?: error("Sign in required")
        db.runTransaction { transaction ->
            val group = transaction.get(groupRef).toObject(Group::class.java) ?: error("Group unavailable")
            check(group.isAdmin(uid)) { "Only this group's creator can moderate reports." }
            val report = transaction.get(reportRef).toObject(ModerationReport::class.java)
                ?: error("Report unavailable")
            check(report.status == ReportStatus.OPEN) { "This report has already been reviewed." }
            transaction.update(
                reportRef,
                mapOf(
                    "status" to resolution,
                    "resolution" to resolution,
                    "resolvedAt" to FieldValue.serverTimestamp(),
                ),
            )
        }.await()
    }

    // ---- Agenda de la casa (tareas/actividades) ----

    /** Actividades del grupo, más recientes primero. */
    fun observeTasks(groupId: String): Flow<List<HouseTask>> = callbackFlow {
        val registration = groups.document(groupId).collection("tasks")
            .orderBy("date", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents
                    ?.mapNotNull { it.toObject(HouseTask::class.java)?.copy(id = it.id) }
                    ?: emptyList()
                trySend(list)
            }
        awaitClose { registration.remove() }
    }

    suspend fun addTask(
        groupId: String,
        title: String,
        notes: String,
        memberId: String,
        date: Timestamp,
        recurDays: Long,
        nextDueOverride: Timestamp? = null,
    ) {
        // Con fecha personalizada, el ciclo pasa a ser la distancia entre la
        // fecha de la tarea y esa próxima fecha (para reprogramar con "Hecho hoy").
        val effectiveRecurDays = if (nextDueOverride != null) {
            maxOf(1L, Math.round((nextDueOverride.seconds - date.seconds) / 86_400.0))
        } else {
            recurDays
        }
        groups.document(groupId).collection("tasks").add(
            mapOf(
                "title" to title.trim(),
                "notes" to notes.trim(),
                "memberId" to memberId,
                "date" to date,
                "recurDays" to effectiveRecurDays,
                "nextDue" to (nextDueOverride ?: nextDueFrom(date, recurDays)),
            )
        ).await()
    }

    /** Edita una actividad existente. [keepClosed] preserva entradas ya cerradas. */
    suspend fun updateTask(
        groupId: String,
        taskId: String,
        title: String,
        notes: String,
        memberId: String,
        date: Timestamp,
        recurDays: Long,
        nextDueOverride: Timestamp? = null,
        keepClosed: Boolean = false,
    ) {
        val effectiveRecurDays = if (nextDueOverride != null) {
            maxOf(1L, Math.round((nextDueOverride.seconds - date.seconds) / 86_400.0))
        } else {
            recurDays
        }
        val nextDue = nextDueOverride
            ?: if (keepClosed) null else nextDueFrom(date, recurDays)
        groups.document(groupId).collection("tasks").document(taskId).update(
            mapOf(
                "title" to title.trim(),
                "notes" to notes.trim(),
                "memberId" to memberId,
                "date" to date,
                "recurDays" to effectiveRecurDays,
                "nextDue" to nextDue,
            )
        ).await()
    }

    /**
     * Marca una tarea recurrente como hecha hoy: cierra la entrada anterior
     * (deja de estar pendiente) y crea una nueva con la fecha de hoy y el
     * mismo ciclo de repetición.
     */
    suspend fun completeTask(groupId: String, task: HouseTask, byMemberId: String) {
        val tasks = groups.document(groupId).collection("tasks")
        val now = Timestamp.now()
        db.runBatch { batch ->
            batch.update(tasks.document(task.id), "nextDue", null)
            batch.set(
                tasks.document(),
                mapOf(
                    "title" to task.title,
                    "notes" to task.notes,
                    "memberId" to byMemberId,
                    "date" to now,
                    "recurDays" to task.recurDays,
                    "nextDue" to nextDueFrom(now, task.recurDays),
                ),
            )
        }.await()
    }

    suspend fun deleteTask(groupId: String, taskId: String) {
        groups.document(groupId).collection("tasks").document(taskId).delete().await()
    }

    suspend fun restoreTask(groupId: String, task: HouseTask) {
        groups.document(groupId).collection("tasks").document(task.id).set(
            mapOf(
                "title" to task.title,
                "notes" to task.notes,
                "memberId" to task.memberId,
                "date" to task.date,
                "recurDays" to task.recurDays,
                "nextDue" to task.nextDue,
                "moderationHidden" to task.moderationHidden,
            )
        ).await()
    }

    // ---- Notas compartidas ----

    /** Notas del grupo, las modificadas más recientemente primero. */
    fun observeNotes(groupId: String): Flow<List<Note>> = callbackFlow {
        val registration = groups.document(groupId).collection("notes")
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents
                    ?.mapNotNull { it.toObject(Note::class.java)?.copy(id = it.id) }
                    ?: emptyList()
                trySend(list)
            }
        awaitClose { registration.remove() }
    }

    suspend fun addNote(groupId: String, title: String, content: String, memberId: String) {
        val now = Timestamp.now()
        groups.document(groupId).collection("notes").add(
            mapOf(
                "title" to title.trim(),
                "content" to content,
                "createdBy" to memberId,
                "createdAt" to now,
                "updatedAt" to now,
            )
        ).await()
    }

    suspend fun updateNote(groupId: String, noteId: String, title: String, content: String) {
        groups.document(groupId).collection("notes").document(noteId).update(
            mapOf(
                "title" to title.trim(),
                "content" to content,
                "updatedAt" to Timestamp.now(),
            )
        ).await()
    }

    suspend fun deleteNote(groupId: String, noteId: String) {
        groups.document(groupId).collection("notes").document(noteId).delete().await()
    }

    suspend fun restoreNote(groupId: String, note: Note) {
        groups.document(groupId).collection("notes").document(note.id).set(
            mapOf(
                "title" to note.title,
                "content" to note.content,
                "createdBy" to note.createdBy,
                "createdAt" to note.createdAt,
                "updatedAt" to note.updatedAt,
                "moderationHidden" to note.moderationHidden,
            )
        ).await()
    }

    private fun nextDueFrom(date: Timestamp, recurDays: Long): Timestamp? =
        if (recurDays > 0) Timestamp(date.seconds + recurDays * 86_400, 0) else null

    private fun newMemberId(): String = db.collection("ids").document().id

    private fun generateInviteCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // sin caracteres ambiguos
        val random = SecureRandom()
        return (1..12).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }
}
