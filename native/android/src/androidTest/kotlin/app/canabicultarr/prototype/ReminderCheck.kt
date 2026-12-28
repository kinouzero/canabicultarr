package app.canabicultarr.prototype

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.Plant
import app.canabicultarr.engine.RecordRequest
import app.canabicultarr.engine.Reminder
import app.canabicultarr.engine.ScheduledReminder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal fun checkActivityWindows() {
    val paris = ZoneId.of("Europe/Paris")
    fun window(days: Int, date: String) = RecordRequest.Workspace("dailyActivity", "site:$days")
        .withActivityWindow(LocalDate.parse(date).atTime(12, 0).atZone(paris))
    val week = window(7, "2026-03-29")
    check(week.firstDay == "2026-03-23" && week.dayStarts.size == 8)
    check(week.dayStarts.last() - week.dayStarts[6] == 23 * 3_600_000L)
    val month = window(30, "2026-10-25")
    check(month.firstDay == "2026-09-26" && month.dayStarts.size == 31)
    check(month.dayStarts.last() - month.dayStarts[29] == 25 * 3_600_000L)
    val overview = RecordRequest.Workspace("overview", "site")
    check(overview.reportExport() == RecordRequest.ExportReport("overview", "site"))
    for (query in listOf(week, month)) {
        val export = query.reportExport()
        check(export.firstDay == query.firstDay && export.dayStarts == query.dayStarts)
        val now = java.time.Instant.ofEpochMilli(query.dayStarts.last() - 1).atZone(paris)
        val pdf = overview.withActivityWindow(now, query.dayStarts.size - 1).reportExport()
        check(pdf == export.copy(screen = "overview", id = "site"))
    }
}

internal fun checkScheduleWindows(labels: JSONObject) {
    val paris = ZoneId.of("Europe/Paris")
    fun suggested(value: String) = defaultReminderTime(LocalDateTime.parse(value).atZone(paris))
    check(suggested("2026-03-29T01:30") == LocalDateTime.parse("2026-03-29T03:30"))
    check(suggested("2026-10-25T01:30") == LocalDateTime.parse("2026-10-25T03:00"))
    check(suggested("2026-10-25T02:30") == LocalDateTime.parse("2026-10-25T03:00"))
    check(suggested("2026-12-31T23:15:12") == LocalDateTime.parse("2027-01-01T00:15"))

    val spring = LocalDate.of(2026, 3, 29)
    val midnight = spring.atStartOfDay(paris)
    val start = midnight.toInstant().toEpochMilli()
    check(labels.overdueLabel(start + 1, midnight) == null)
    check(labels.overdueLabel(start, midnight) == labels.getString("overdue"))
    val tomorrow = midnight.plusDays(1)
    val oneDayLate = labels.getString("daysLate").replace("{days}", "1")
    check(labels.overdueLabel(start, tomorrow) == oneDayLate)
    val beforeMidnight = tomorrow.minusMinutes(1).toInstant().toEpochMilli()
    check(labels.overdueLabel(beforeMidnight, tomorrow) == oneDayLate)
    check(labels.overdueLabel(beforeMidnight, tomorrow.withZoneSameInstant(ZoneId.of("UTC"))) == labels.getString("overdue"))

    val week = AgendaWindow(spring).select(spring)
    val schedule = week.request(2, paris)
    check(schedule.page == 2 && schedule.dayStarts.size == 8)
    check(week.selectedDayIndex == 6 && week.select(spring).selectedDayIndex == null)
    check(schedule.from == schedule.dayStarts[6] && schedule.until == schedule.dayStarts[7])
    check(schedule.until!! - schedule.from!! == 23 * 3_600_000L)
    val cleared = week.select(spring).request(1, paris)
    check(cleared.from == null && cleared.until == null && cleared.dayStarts == schedule.dayStarts)
    val fall = AgendaWindow(LocalDate.of(2026, 10, 25), monthly = true)
    val adjacent = fall.select(LocalDate.of(2026, 11, 1))
    check(adjacent.selectedDayIndex == 34 && adjacent.shift(1).selectedDayIndex == null)
    check(adjacent.dayStarts(paris)[34] == LocalDate.of(2026, 11, 1).atStartOfDay(paris).toInstant().toEpochMilli())
    val spans = fall.request(1, paris).dayStarts.zipWithNext { a, b -> b - a }
    check(spans.size == 35 && spans.count { it == 25 * 3_600_000L } == 1)
    check(fall.shift(1).request(1, paris).dayStarts.size == 43)
    check(AgendaWindow(LocalDate.of(2027, 2, 1), monthly = true).request(1, paris).dayStarts.size == 29)
    check(week.shift(1).day == null)
    val history = week.copy(history = true)
    check(!schedule.history && history.request(2, paris) == schedule.copy(history = true))
    check(history.select(spring).request(1, paris) == cleared.copy(history = true))
    val following = history.shift(1).request(1, paris)
    check(following.history && following.from == null && following.dayStarts.first() == schedule.dayStarts.last())
    check(schedule.siteId == null)
    val siteWeek = AgendaWindow(spring, siteId = "east").select(spring)
    check(siteWeek.request(2, paris) == schedule.copy(siteId = "east"))
    check(siteWeek.copy(history = true).shift(1).request(1, paris) == following.copy(siteId = "east"))
}

internal fun checkReminders(context: Context, local: AndroidSites, step: String) {
    checkActivityWindows()
    val labels = context.appLabels()
    checkScheduleWindows(labels)
    val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    fun refresh(enable: Boolean? = null): ReminderAlerts.Status {
        val done = CountDownLatch(1)
        ReminderAlerts.refresh(context, enable, finished = done::countDown)
        check(done.await(10, TimeUnit.SECONDS))
        return ReminderAlerts.status.value
    }
    fun awaitNotice(visible: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (manager.activeNotifications.isNotEmpty() != visible) {
            check(SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(100)
        }
    }

    val reminder = local.execute(RecordRequest.Agenda()).data.single() as ScheduledReminder
    if (step == "alerts-background") {
        val deadline = System.currentTimeMillis() + 12000
        check(local.execute(RecordRequest.UpdateReminder(reminder.id, "Private task", deadline)).status == 200)
        check(refresh(enable = true) == ReminderAlerts.Status.Enabled)
        check(manager.activeNotifications.isEmpty())
        return
    }
    if (step == "alerts-denied") {
        check(refresh() == ReminderAlerts.Status.Off)
        check(refresh(enable = true) == ReminderAlerts.Status.Blocked)
        check(manager.activeNotifications.isEmpty())
        return
    }

    // The preference survives the permission change and a cold start.
    check(refresh() == ReminderAlerts.Status.Enabled)
    fun reschedule(time: Long) {
        check(local.execute(RecordRequest.UpdateReminder(reminder.id, "Private task", time)).status == 200)
        check(refresh() == ReminderAlerts.Status.Enabled)
    }
    val plant = local.execute(RecordRequest.GetPlant(reminder.plantId)).data.single() as Plant
    val settings = context.getSharedPreferences("local-reminders", Context.MODE_PRIVATE)
    fun siteAlerts(manual: Boolean, cycle: Boolean = true) {
        val values = mapOf("manual" to manual.toString(), "cycle" to cycle.toString())
        val request = RecordRequest.Workspace("siteNotifications", plant.siteId, save = true, values = values)
        check(local.execute(request).status == 200)
        check(refresh() == ReminderAlerts.Status.Enabled)
    }
    val first = System.currentTimeMillis() + 3000
    reschedule(first)
    reschedule(first + 60000)
    Thread.sleep((first - System.currentTimeMillis() + 100).coerceIn(0, 3200))
    check(refresh() == ReminderAlerts.Status.Enabled)
    check(manager.activeNotifications.isEmpty())

    fun deliver(deadline: Long) {
        Thread.sleep((deadline - System.currentTimeMillis() + 100).coerceIn(0, 3200))
        check(refresh() == ReminderAlerts.Status.Enabled)
        awaitNotice(true)
    }
    fun checkStillVisible(postTime: Long) {
        // Give the notification service time to apply a cancellation or replacement.
        Thread.sleep(500)
        check(manager.activeNotifications.singleOrNull()?.postTime == postTime)
    }
    val due = System.currentTimeMillis() + 3000
    val other = local.execute(RecordRequest.AddReminder(reminder.plantId, "Second task", due)).data.single() as Reminder
    reschedule(due)
    deliver(due)
    val original = manager.activeNotifications.single()
    val notice = original.notification
    check(notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString() == labels.getString("agenda"))
    check(notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString() == labels.getString("localAlertBody"))
    check(notice.contentIntent != null && notice.category == Notification.CATEGORY_REMINDER)
    check(local.execute(RecordRequest.CompleteReminder(reminder.id)).status == 200)
    check(refresh() == ReminderAlerts.Status.Enabled)
    // A shared alert must survive completion of just one of the two tasks.
    checkStillVisible(original.postTime)
    check(local.execute(RecordRequest.UpdateReminder(other.id, other.label, due + 120000)).status == 200)
    check(refresh() == ReminderAlerts.Status.Enabled)
    awaitNotice(false)

    // A site can pause delivery without losing the reminder, then restore its next alarm.
    siteAlerts(manual = false)
    check(settings.getLong("next", -1L) == 0L)
    check(local.execute(RecordRequest.Agenda()).data.single().id == other.id)
    siteAlerts(manual = true)
    check(settings.getLong("next", -1L) == due + 120000)

    // Closing a stage retires its own deadline, not the independent task alongside it.
    val nextDue = System.currentTimeMillis() + 3000
    // The iOS round trip already advanced this fixture to growth.
    val stage = RecordRequest.RecordStage(reminder.plantId, "flowering", dueAt = nextDue, reminderLabel = "Stage task")
    check(local.execute(stage).status == 201)
    check(local.execute(RecordRequest.UpdateReminder(other.id, other.label, nextDue)).status == 200)
    check(refresh() == ReminderAlerts.Status.Enabled)
    deliver(nextDue)
    val second = manager.activeNotifications.single()
    // A shared alert is still relevant if either its manual task or cycle deadline remains.
    siteAlerts(manual = false)
    checkStillVisible(second.postTime)
    siteAlerts(manual = true, cycle = false)
    checkStillVisible(second.postTime)
    siteAlerts(manual = true)
    check(local.execute(RecordRequest.RecordStage(reminder.plantId, "hanging_drying")).status == 201)
    check(refresh() == ReminderAlerts.Status.Enabled)
    checkStillVisible(second.postTime)
    siteAlerts(manual = false)
    awaitNotice(false)
    siteAlerts(manual = true)
    check(manager.activeNotifications.isEmpty())
    check(local.execute(RecordRequest.CompleteReminder(other.id)).status == 200)
    // The completed task remains visible in the calendar, never in the alarm queue.
    val zone = ZoneId.systemDefault()
    val calendar = AgendaWindow(LocalDate.now(zone), history = true)
    val activities = local.execute(calendar.request(1, zone)).data.filterIsInstance<ScheduledReminder>()
    check(activities.any { it.activityKey == "agendaCompleted" && it.label == other.label && it.plantId == other.plantId })
    val pending = local.execute(RecordRequest.Agenda())
    check(pending.status == 200 && pending.data.isEmpty())
    check(refresh() == ReminderAlerts.Status.Enabled)
    awaitNotice(false)
    check(settings.getLong("next", -1L) == 0L)
    check(refresh(enable = false) == ReminderAlerts.Status.Off)
    checkHarvestForm(local, reminder.plantId)
}

internal fun checkHarvestForm(local: AndroidSites, plantId: String) {
    val request = RecordRequest.Workspace("lifecycle", plantId)
    val weight = "harvestWeightGrams"
    fun fields(vararg edits: Pair<String, String>) =
        checkNotNull(local.execute(request).panel).lifecycleFields(mapOf(*edits))

    check(fields("stage" to "maturation").none { it.key == weight })
    check(local.execute(RecordRequest.RecordStage(plantId, "curing")).status == 201)
    check(fields().single { it.key == weight }.required)
    check(fields("stage" to "archived", weight to "15").none { it.key == weight })
    check(fields("stage" to "maturation").single { it.key == weight }.required)
}
