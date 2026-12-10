// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.view.View
import android.widget.Button
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/** Have accessibility services present this clickable view as a button. */
fun View.announceAsButton() {
    ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(
            host: View, info: AccessibilityNodeInfoCompat,
        ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
        }
    })
}

/** Expanded/collapsed and the like, read after the view's description. */
fun View.stateDescriptionCompat(state: String) {
    ViewCompat.setStateDescription(this, state)
}
