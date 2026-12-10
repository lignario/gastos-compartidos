package com.gastos.compartidos.ui.groupdetail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gastos.compartidos.R
import com.gastos.compartidos.data.Group
import com.gastos.compartidos.data.ModerationReport
import com.gastos.compartidos.data.ReportStatus

data class ReportTarget(
    val collection: String,
    val id: String,
    val label: String,
)

private data class ReportReasonChoice(val code: String, val label: Int)

private val reportReasons = listOf(
    ReportReasonChoice("INAPPROPRIATE", R.string.report_reason_inappropriate),
    ReportReasonChoice("HARASSMENT", R.string.report_reason_harassment),
    ReportReasonChoice("PERSONAL_INFO", R.string.report_reason_personal_info),
    ReportReasonChoice("OTHER", R.string.report_reason_other),
)

@Composable
fun SubmitReportDialog(
    targets: List<ReportTarget>,
    onDismiss: () -> Unit,
    onSubmit: (ReportTarget, String, String) -> Unit,
) {
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    var targetMenu by remember { mutableStateOf(false) }
    var reasonMenu by remember { mutableStateOf(false) }
    var reasonIndex by rememberSaveable { mutableIntStateOf(0) }
    var details by rememberSaveable { mutableStateOf("") }
    val selectedTarget = targets.getOrNull(selectedIndex)
    val selectedReason = reportReasons.getOrNull(reasonIndex) ?: reportReasons.last()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.report_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (targets.isEmpty()) {
                    Text(stringResource(R.string.report_no_targets))
                } else {
                    Text(stringResource(R.string.report_choose_target))
                    androidx.compose.foundation.layout.Box {
                        OutlinedButton(onClick = { targetMenu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                selectedTarget?.label.orEmpty(),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DropdownMenu(expanded = targetMenu, onDismissRequest = { targetMenu = false }) {
                            targets.forEachIndexed { index, target ->
                                DropdownMenuItem(
                                    text = { Text(target.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                    onClick = {
                                        selectedIndex = index
                                        targetMenu = false
                                    },
                                )
                            }
                        }
                    }
                    androidx.compose.foundation.layout.Box {
                        OutlinedButton(onClick = { reasonMenu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(selectedReason.label))
                        }
                        DropdownMenu(expanded = reasonMenu, onDismissRequest = { reasonMenu = false }) {
                            reportReasons.forEachIndexed { index, reason ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(reason.label)) },
                                    onClick = {
                                        reasonIndex = index
                                        reasonMenu = false
                                    },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = details,
                        onValueChange = { details = it.take(500) },
                        label = { Text(stringResource(R.string.report_details_optional)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.report_admin_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedTarget != null,
                onClick = { selectedTarget?.let { onSubmit(it, selectedReason.code, details) } },
            ) { Text(stringResource(R.string.report_send)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
fun ModerationInboxDialog(
    reports: List<ModerationReport>,
    group: Group,
    onDismiss: () -> Unit,
    onHideContent: (ModerationReport) -> Unit,
    onBlockMember: (ModerationReport) -> Unit,
    onDismissReport: (ModerationReport) -> Unit,
    onUnblockMember: (String) -> Unit,
) {
    var reportToBlock by remember { mutableStateOf<ModerationReport?>(null) }
    var memberToUnblock by remember { mutableStateOf<String?>(null) }
    val openReports = reports.filter { it.status == ReportStatus.OPEN }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.moderation_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (openReports.isEmpty()) {
                    Text(stringResource(R.string.moderation_no_reports))
                }
                openReports.forEach { report ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(report.targetLabel, style = MaterialTheme.typography.titleSmall)
                            Text(reasonLabel(report.reason), style = MaterialTheme.typography.bodyMedium)
                            if (report.details.isNotBlank()) Text(report.details)
                            Text(
                                stringResource(
                                    R.string.reported_by,
                                    group.memberNames[report.reporterMemberId].orEmpty(),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                            Row {
                                if (report.targetCollection == "members") {
                                    val targetUid = group.memberClaims[report.targetMemberId]
                                    val isCreator = targetUid != null && group.isAdmin(targetUid)
                                    TextButton(
                                        enabled = !isCreator,
                                        onClick = { reportToBlock = report },
                                    ) { Text(stringResource(R.string.block_member)) }
                                } else {
                                    TextButton(onClick = { onHideContent(report) }) {
                                        Text(stringResource(R.string.hide_reported_content))
                                    }
                                }
                                TextButton(onClick = { onDismissReport(report) }) {
                                    Text(stringResource(R.string.dismiss_report))
                                }
                            }
                        }
                    }
                }

                if (group.blockedMemberIds.isNotEmpty()) {
                    Text(
                        stringResource(R.string.blocked_members_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    group.blockedMemberIds.forEach { memberId ->
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(
                                group.memberNames[memberId].orEmpty(),
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { memberToUnblock = memberId }) {
                                Text(stringResource(R.string.unblock_member))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )

    reportToBlock?.let { report ->
        AlertDialog(
            onDismissRequest = { reportToBlock = null },
            title = { Text(stringResource(R.string.block_member)) },
            text = {
                Text(stringResource(R.string.block_member_confirmation, report.targetLabel))
            },
            confirmButton = {
                TextButton(onClick = {
                    onBlockMember(report)
                    reportToBlock = null
                }) { Text(stringResource(R.string.block_member)) }
            },
            dismissButton = {
                TextButton(onClick = { reportToBlock = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    memberToUnblock?.let { memberId ->
        AlertDialog(
            onDismissRequest = { memberToUnblock = null },
            title = { Text(stringResource(R.string.unblock_member)) },
            text = {
                Text(stringResource(R.string.unblock_member_confirmation, group.memberNames[memberId].orEmpty()))
            },
            confirmButton = {
                TextButton(onClick = {
                    onUnblockMember(memberId)
                    memberToUnblock = null
                }) { Text(stringResource(R.string.unblock_member)) }
            },
            dismissButton = {
                TextButton(onClick = { memberToUnblock = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun reasonLabel(reason: String): String {
    val resource = reportReasons.firstOrNull { it.code == reason }?.label ?: R.string.report_reason_other
    return stringResource(resource)
}
