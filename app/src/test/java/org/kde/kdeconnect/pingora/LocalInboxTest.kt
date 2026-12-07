/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,application=Application::class,sdk=[23])
class LocalInboxTest {
    @Test fun searchReportsTheLockStateUsedToFilterRows() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val preferences = SharingPolicy.preferences(context)
        val previewKey = "preview-peer.show_locked"
        LocalInbox.clear(context)
        try {
            preferences.edit().putBoolean(previewKey, true).apply()
            for (peer in listOf("private-peer", "preview-peer")) {
                LocalInbox.receive(context, peer, JSONObject()
                    .put("source", "synthetic-source")
                    .put("version", "1")
                    .put("app", "synthetic-app")
                    .put("title", "Synthetic title")
                    .put("snapshot", true))
            }

            keyguard.setIsDeviceLocked(false)
            val unlocked = LocalInbox.search(context, "Synthetic title")
            assertFalse(unlocked.locked)
            assertTrue(unlocked.healthy)
            assertEquals(setOf("private-peer", "preview-peer"), unlocked.items.map { it.getString("peer") }.toSet())

            keyguard.setIsDeviceLocked(true)
            val locked = LocalInbox.search(context, "Synthetic title")
            assertTrue(locked.locked)
            assertEquals(listOf("preview-peer"), locked.items.map { it.getString("peer") })
        } finally {
            keyguard.setIsDeviceLocked(false)
            preferences.edit().remove(previewKey).apply()
            LocalInbox.clear(context)
        }
    }

    @Test fun staleRemovalCannotCloseNewerConversationAndUnlockedContentIsReadable(){
        val context=ApplicationProvider.getApplicationContext<Application>()
        val manager=context.getSystemService(NotificationManager::class.java)
        LocalInbox.clear(context)
        fun notice(version:String)=JSONObject().put("source","synthetic-source").put("version",version).put("app","synthetic-app").put("conversation","synthetic-thread").put("title","Synthetic title").put("body","Synthetic body $version")
        LocalInbox.receive(context,"synthetic-peer",notice("one"))
        LocalInbox.receive(context,"synthetic-peer",notice("two"))
        assertEquals(1,manager.activeNotifications.size)
        LocalInbox.removed(context,"synthetic-peer","synthetic-source","one")
        assertEquals(1,manager.activeNotifications.size)
        assertEquals("Synthetic body two",manager.activeNotifications.single().notification.extras.getCharSequence("android.text").toString())
        LocalInbox.removed(context,"synthetic-peer","synthetic-source","two")
        assertEquals(0,manager.activeNotifications.size)
        LocalInbox.clear(context)
    }
}
