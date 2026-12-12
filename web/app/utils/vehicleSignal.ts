/**
 * How long a vehicle may go without reporting before the map shows it as having lost its signal.
 * The backend already flags a vehicle `stale` after a few missed polls (about a minute), which
 * also covers a vehicle that reports but can't be matched; this threshold singles out the ones
 * that have stopped reporting altogether. The vehicle list API drops a vehicle an hour after its
 * last report.
 */
export const SIGNAL_LOST_AFTER_SEC = 5 * 60

/** Whether a vehicle last reported at [reportTs] (ISO 8601) has gone silent for too long at [nowMs]. */
export function isSignalLost(reportTs: string, nowMs: number): boolean {
  const reportedMs = Date.parse(reportTs)
  if (Number.isNaN(reportedMs)) return false
  return nowMs - reportedMs >= SIGNAL_LOST_AFTER_SEC * 1000
}
