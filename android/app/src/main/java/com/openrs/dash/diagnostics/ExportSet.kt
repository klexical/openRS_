package com.openrs.dash.diagnostics

/**
 * The sets TRIP's "Choose what's included" sheet offers for one drive's export (#708): what a set holds is decided
 * here and nowhere else, so the sheet's text and the ZIP agree. The files themselves are unchanged.
 */
enum class ExportSet(val title: String, val detail: String) {
    DRIVE("A drive", "The route, speeds, temperatures and laps of this drive. For you, or for a lap-timer app."),
    CAR_CHECK("Car check", "This session's fault codes, what each module answered, the raw log and the app's own log. " +
        "For when something looks wrong."),
    EVERYTHING("Everything", "This drive plus this session's car check. The full set, for reporting a problem.");

    /** The export's files for this set; [lapTimerFormats] adds the two lap-timer files to a set that holds the drive. */
    fun components(lapTimerFormats: Boolean): Set<ExportComponent> {
        val base = when (this) {
            DRIVE -> DRIVE_FILES
            CAR_CHECK -> CAR_CHECK_FILES
            EVERYTHING -> DRIVE_FILES + CAR_CHECK_FILES
        }
        return if (lapTimerFormats && holdsDrive) base + LAP_TIMER_FILES else base
    }

    /** Car check carries no drive, so it has no lap-timer files to add. */
    val holdsDrive: Boolean get() = this != CAR_CHECK

    companion object {
        const val SHEET_TITLE = "Choose what's included"
        const val LAP_TIMER_TITLE = "Add lap-timer formats"
        const val LAP_TIMER_DETAIL = "RaceChrono and TrackAddict files"
        const val EXPORT_BUTTON = "EXPORT LOGS"

        val DRIVE_FILES = setOf(
            ExportComponent.DRIVE_CSV, ExportComponent.DRIVE_GPX, ExportComponent.SUMMARY, ExportComponent.PROFILE_JSON
        )
        val CAR_CHECK_FILES = setOf(ExportComponent.DIAGNOSTICS, ExportComponent.SLCAN_LOG, ExportComponent.DTC_REPORT)
        val LAP_TIMER_FILES = setOf(ExportComponent.RACECHRONO_CSV, ExportComponent.TRACKADDICT_CSV)
    }
}
