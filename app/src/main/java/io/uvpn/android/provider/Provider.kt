// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android.provider

import android.content.Context

/**
 * A provider: a vendor's code that talks to its organisation's controller
 * and turns its state into a uvpn profile (managed mode).  It is compiled
 * into the vendor's build of the app, which its flavour names, and speaks
 * the provider protocol's [Message]s with the host: requests (tunnel-up,
 * log, account-set) and their replies, and events (tunnel, user).  The
 * host checks the profile, runs the tunnel and shows the account; the
 * provider never talks to uvpn itself.
 *
 * The host calls [start] once, then [receive] for each reply and event, one
 * at a time, on a thread of the provider's own: a provider does its slow
 * work (its controller, a sign-in) elsewhere, so that the host's messages
 * are never held up.  It keeps its own secrets (Android Keystore, its own
 * files); the host holds none.
 */
interface Provider {

    /** The way to the host: [send] may be called from any thread */
    fun interface Link {
        fun send(msg: Message)
    }

    /** The app started: send the account (signed out, or signed in from a
     *  stored session) through @link.  Until the provider sends anything,
     *  the account shows as starting */
    fun start(context: Context, link: Link)

    /** A message from the host: a reply to a request, or an event */
    fun receive(msg: Message)
}
