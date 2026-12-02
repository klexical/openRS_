/**
 * A fault code's status as it reads on screen, under the app's names (#745).
 *
 * The app names a code its module holds from an earlier failure "History". Its scan JSON keeps the stored name
 * ("PERMANENT"); its text summary holds the label, "Permanent" from builds before that change and "History" after. A clear
 * removes such a code, so "Permanent" was never true of it: all three read "History". Any other status reads as the
 * export wrote it.
 */
export function dtcStatusName(status: string): string {
  return isHistory(status) ? 'History' : status
}

/** True for the app's History status under any of its three spellings. */
export function isHistory(status: string): boolean {
  const s = status.trim().toUpperCase()
  return s === 'PERMANENT' || s === 'HISTORY'
}
