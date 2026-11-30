// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.R

/**
 * The menu legend (D131): one plain-language entry for **every** item the
 * dropdown offers.
 *
 * [HelpModel] answers "what is Grom" in seven blocks; this answers the smaller
 * and more common question — "what is this row I am about to tap". Each entry
 * carries three parts:
 *
 *   - `whatRes`  — what the section is, in one breath;
 *   - `whenRes`  — the situation in which someone reaches for it;
 *   - `gainRes`  — what actually changes when it is switched on or run.
 *
 * The list is **derived from [MenuModel]**, never written twice. That is the
 * whole point: the menu is a product decision that changes from release to
 * release, and a legend maintained beside it drifts the first time an entry is
 * added. [GuideModelTest] asserts the two sets are equal for both roles, so a
 * new menu row with no explanation is a red gate rather than a silent omission.
 *
 * The heading is the menu's own `titleRes`, so a renamed section cannot keep an
 * old title here.
 *
 * Static by construction: there is no status document in sight, so nothing on
 * this screen can claim that something is currently running. It explains; it
 * never starts, stops or connects anything.
 */
data class GuideEntry(
    /** Stable key shared with [MenuModel]. */
    val key: String,
    /** The menu title, reused rather than duplicated. */
    val headingRes: Int,
    val whatRes: Int,
    val whenRes: Int,
    val gainRes: Int
)

object GuideModel {

    private data class Text(val what: Int, val whenRes: Int, val gain: Int)

    /**
     * One triple per menu key. Written with explicit resource ids instead of a
     * name convention so a rename in `strings.xml` is a compile error, not a
     * silently missing paragraph.
     */
    private val texts: Map<String, Text> = mapOf(
        MenuModel.KEY_SSH to Text(
            R.string.guide_ssh_what,
            R.string.guide_ssh_when,
            R.string.guide_ssh_get
        ),
        MenuModel.KEY_FLEET to Text(
            R.string.guide_fleet_what,
            R.string.guide_fleet_when,
            R.string.guide_fleet_get
        ),
        MenuModel.KEY_MESH to Text(
            R.string.guide_mesh_what,
            R.string.guide_mesh_when,
            R.string.guide_mesh_get
        ),
        MenuModel.KEY_NOSTR to Text(
            R.string.guide_nostr_what,
            R.string.guide_nostr_when,
            R.string.guide_nostr_get
        ),
        MenuModel.KEY_AI to Text(
            R.string.guide_ai_what,
            R.string.guide_ai_when,
            R.string.guide_ai_get
        ),
        MenuModel.KEY_PROJECTS to Text(
            R.string.guide_projects_what,
            R.string.guide_projects_when,
            R.string.guide_projects_get
        ),
        MenuModel.KEY_APPS to Text(
            R.string.guide_apps_what,
            R.string.guide_apps_when,
            R.string.guide_apps_get
        ),
        MenuModel.KEY_ALERTS to Text(
            R.string.guide_alerts_what,
            R.string.guide_alerts_when,
            R.string.guide_alerts_get
        ),
        MenuModel.KEY_ACCESS to Text(
            R.string.guide_access_what,
            R.string.guide_access_when,
            R.string.guide_access_get
        ),
        MenuModel.KEY_RUNTIME to Text(
            R.string.guide_runtime_what,
            R.string.guide_runtime_when,
            R.string.guide_runtime_get
        ),
        MenuModel.KEY_DOCTOR to Text(
            R.string.guide_doctor_what,
            R.string.guide_doctor_when,
            R.string.guide_doctor_get
        ),
        MenuModel.KEY_UPDATE to Text(
            R.string.guide_update_what,
            R.string.guide_update_when,
            R.string.guide_update_get
        ),
        MenuModel.KEY_INVITE to Text(
            R.string.guide_invite_what,
            R.string.guide_invite_when,
            R.string.guide_invite_get
        ),
        MenuModel.KEY_HELP to Text(
            R.string.guide_help_what,
            R.string.guide_help_when,
            R.string.guide_help_get
        ),
        // The legend explains itself too: it is a row in the same menu, and
        // omitting it would leave exactly the kind of gap this screen exists to
        // close.
        MenuModel.KEY_GUIDE to Text(
            R.string.guide_self_what,
            R.string.guide_self_when,
            R.string.guide_self_get
        )
    )

    /**
     * Every menu entry for the role, in menu order, with its explanation.
     *
     * A key with no text is dropped rather than rendered as an empty block; the
     * test asserts that never happens, so the drop cannot reach a build.
     */
    fun entries(serverRole: Boolean): List<GuideEntry> =
        MenuModel.entries(serverRole).mapNotNull { entry ->
            texts[entry.key]?.let { text ->
                GuideEntry(
                    key = entry.key,
                    headingRes = entry.titleRes,
                    whatRes = text.what,
                    whenRes = text.whenRes,
                    gainRes = text.gain
                )
            }
        }

    /** The three part labels, in the order each entry renders them. */
    fun whatLabelRes(): Int = R.string.guide_label_what

    fun whenLabelRes(): Int = R.string.guide_label_when

    fun gainLabelRes(): Int = R.string.guide_label_gain

    /**
     * The closing line. It says what the screen is — an explanation — so nobody
     * expects tapping it to change the server.
     */
    fun footnoteRes(): Int = R.string.guide_footnote
}
