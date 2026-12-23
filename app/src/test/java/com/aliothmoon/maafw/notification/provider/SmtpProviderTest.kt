package com.aliothmoon.maafw.notification.provider

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.TestSources
import com.aliothmoon.maafw.notification.NotificationKind
import com.aliothmoon.maafw.notification.NotificationLogLine
import com.aliothmoon.maafw.notification.NotificationSettingsManager
import com.aliothmoon.maafw.runner.RunLogKind
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class SmtpProviderTest {

    private val rawTemplate: String by lazy {
        TestSources.resolve("src/main/res/raw/smtp_email_template.html").readText(Charsets.UTF_8)
    }

    private fun provider(appLabel: String = "MyRunner"): SmtpProvider {
        val pm = mockk<PackageManager>()
        val appInfo = mockk<ApplicationInfo> {
            every { loadLabel(pm) } returns appLabel
        }
        val ctx = mockk<Context> {
            every { applicationContext } returns this
            every { applicationInfo } returns appInfo
            every { packageManager } returns pm
            every { resources } returns null
            every { getString(R.string.app_name) } returns "MaaFwApp"
            every { getString(R.string.notification_email_page_title, appLabel) } returns "$appLabel Notification"
            every { getString(R.string.notification_email_subtitle) } returns "AUTOMATION NOTIFICATION"
            every { getString(R.string.notification_email_hello) } returns "You have a new notification."
            every { getString(R.string.notification_email_chip_notification) } returns "NOTIFICATION"
            every { getString(R.string.notification_email_chip_task_complete) } returns "COMPLETED"
            every { getString(R.string.notification_email_chip_task_error) } returns "ERROR"
            every {
                getString(R.string.notification_email_footer_line_one, appLabel)
            } returns "Configured in $appLabel."
            every { getString(R.string.notification_email_footer_line_two) } returns "Do not reply."
            every { getString(R.string.notification_email_external_notification) } returns "EXTERNAL NOTIFICATION"
        }
        return SmtpProvider(
            context = ctx,
            settingsManager = mockk<NotificationSettingsManager>(),
            templateProvider = { rawTemplate },
            clock = { LocalDateTime.of(2026, 12, 24, 9, 30) },
        )
    }

    @Test
    fun `html template is brand-free and uses appLabel`() {
        val smtp = provider(appLabel = "CustomShell")
        val html = smtp.buildHtmlBody(
            title = "All tasks completed",
            content = smtp.renderContent("3 tasks finished", emptyList()),
            kind = NotificationKind.TASK_COMPLETE,
        )

        assertTrue(html.contains("CustomShell"))
        assertTrue(html.contains("Configured in CustomShell."))
        assertTrue(html.contains("#1f883d"))
        assertTrue(html.contains("COMPLETED"))
        assertTrue(html.contains("2026-12-24 09:30"))

        val lower = html.lowercase()
        assertFalse("template must not reference Arknights", "arknights" in lower)
        assertFalse("template must not reference maa-logo", "maa-logo" in lower)
        assertFalse("template must not reference maa.plus", "maa.plus" in lower)
        assertFalse("template must not reference prts.plus", "prts.plus" in lower)
        assertFalse("template must not reference Doctor greeting", "doctor," in lower)
        assertFalse("template must not contain unresolved tokens", Regex("""\{[a-zA-Z]+\}""").containsMatchIn(html))
    }

    @Test
    fun `status chip reflects NotificationKind semantics`() {
        val smtp = provider()

        val errHtml = smtp.buildHtmlBody("Partial", "body", NotificationKind.TASK_COMPLETE_WITH_ERRORS)
        assertTrue(errHtml.contains("#d1242f"))
        assertTrue(errHtml.contains("ERROR"))

        val failHtml = smtp.buildHtmlBody("Failed", "body", NotificationKind.TASK_ERROR)
        assertTrue(failHtml.contains("#d1242f"))
        assertTrue(failHtml.contains("ERROR"))

        val neutralHtml = smtp.buildHtmlBody("Test", "body", null)
        assertTrue(neutralHtml.contains("background-color:#111214"))
        assertTrue(neutralHtml.contains("NOTIFICATION"))
    }

    @Test
    fun `renders RunLogKind colors and escapes html without double-expanding tokens`() {
        val smtp = provider(appLabel = "Runner<1>")
        val logs = listOf(
            NotificationLogLine("09:00:01", RunLogKind.Info, "step {title}"),
            NotificationLogLine("09:00:02", RunLogKind.Success, "done <ok>"),
            NotificationLogLine("09:00:03", RunLogKind.Warning, "warn"),
            NotificationLogLine("09:00:04", RunLogKind.Error, "boom"),
            NotificationLogLine("09:00:05", RunLogKind.Focus, "focus note"),
            NotificationLogLine("09:00:06", RunLogKind.Agent, "agent out"),
        )
        val content = smtp.renderContent("Summary <b>{content}</b>", logs)
        val html = smtp.buildHtmlBody("Run <1> {greeting}", content, NotificationKind.TASK_ERROR)

        assertTrue(html.contains("Runner&lt;1&gt;"))
        assertTrue(html.contains("Run &lt;1&gt; {greeting}"))
        assertTrue(html.contains("Summary &lt;b&gt;{content}&lt;/b&gt;"))
        assertTrue(html.contains("class='log-info' style='color:#0b7285;'"))
        assertTrue(html.contains("step {title}"))
        assertTrue(html.contains("class='log-success' style='color:#1f883d;'"))
        assertTrue(html.contains("done &lt;ok&gt;"))
        assertTrue(html.contains("class='log-warning' style='color:#9a6700;'"))
        assertTrue(html.contains("class='log-error' style='color:#cf222e;'"))
        assertTrue(html.contains("class='log-focus' style='color:#0969da;'"))
        assertTrue(html.contains("class='log-trace' style='color:#6e7681;'"))
    }

    @Test
    fun `plainNotificationContent keeps body-first text formatting for non-email providers`() {
        val logs = listOf(
            NotificationLogLine("09:00:01", RunLogKind.Info, "started"),
            NotificationLogLine("09:00:02", RunLogKind.Success, "finished"),
        )
        assertEquals(
            "Done\n\n[09:00:01] started\n[09:00:02] finished",
            plainNotificationContent("Done", logs),
        )
        assertEquals("Done", plainNotificationContent("Done", emptyList()))
    }
}
