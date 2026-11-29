import { useStore } from '../../store'
/** The page's one selection (lib/selection.ts): the range and the cursor, read by the adapter. */
export function useSelection() {
  const range = useStore((s) => s.selection.range)
  const cursor = useStore((s) => s.selection.cursor)
  return { range, cursor }
}
