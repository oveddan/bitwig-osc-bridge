import { useEffect, useRef, useState } from 'react';
import type { Snapshot } from '../api';
import { ProbesPanel } from './ProbesPanel';
import { RemotesPanel } from './RemotesPanel';

interface Props {
  snapshot: Snapshot;
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onRefetch: () => Promise<void>;
}

type BitwigMode = 'probes' | 'browse';

// Single "Bitwig" panel folding the old Probes / Remotes sibling columns
// into one column with a mode toggle. Mode state lives here (not lifted to
// App) since nothing outside this panel needs it; switching modes must not
// reset either sub-panel's own state (filter text, collapse state, pending
// page selects, …) — that's naturally true here since ProbesPanel and
// RemotesPanel are simply mounted/unmounted by `mode` while their own
// internal state lives in their own hooks, and neither panel reads `mode`.
export function BitwigPanel({ snapshot, selectedCoord, flashCoord, onFlashDone, onSelect, onRefetch }: Props) {
  // Lazily default to 'browse' when the snapshot has no probes (legacy
  // extension build), so the panel doesn't dead-end on a "Probes require a
  // newer OSC Bridge extension build" message the user has to escape from
  // manually. Once the user picks a mode themselves, stop overriding it.
  const [mode, setMode] = useState<BitwigMode>(() => ((snapshot.probes?.length ?? 0) === 0 ? 'browse' : 'probes'));
  const userSetModeRef = useRef(false);

  useEffect(() => {
    if (!userSetModeRef.current && (snapshot.probes?.length ?? 0) === 0) {
      setMode('browse');
    }
  }, [snapshot.probes]);

  function selectMode(next: BitwigMode) {
    userSetModeRef.current = true;
    setMode(next);
  }

  return (
    <>
      <div className="panel-head">
        <h2>Bitwig</h2>
        <div className="chip-row" role="group" aria-label="Bitwig view">
          <button
            type="button"
            className={'chip' + (mode === 'probes' ? ' active' : '')}
            aria-pressed={mode === 'probes'}
            onClick={() => selectMode('probes')}
          >
            Probes
          </button>
          <button
            type="button"
            className={'chip' + (mode === 'browse' ? ' active' : '')}
            aria-pressed={mode === 'browse'}
            onClick={() => selectMode('browse')}
          >
            Browse all remotes
          </button>
        </div>
      </div>
      {/* Both sub-panels stay mounted (hidden via CSS rather than
          unmounted) so switching modes never resets their own state —
          RemotesPanel's filter text, ProbesPanel's pending-page timers,
          any future collapse state, etc. */}
      <div className={'bitwig-mode-slot' + (mode === 'probes' ? '' : ' is-hidden')}>
        <ProbesPanel
          snapshot={snapshot}
          selectedCoord={selectedCoord}
          flashCoord={flashCoord}
          onFlashDone={onFlashDone}
          onSelect={onSelect}
          onRefetch={onRefetch}
        />
      </div>
      <div className={'bitwig-mode-slot' + (mode === 'browse' ? '' : ' is-hidden')}>
        <RemotesPanel
          snapshot={snapshot}
          selectedCoord={selectedCoord}
          flashCoord={flashCoord}
          onFlashDone={onFlashDone}
          onSelect={onSelect}
          onRefetch={onRefetch}
        />
      </div>
    </>
  );
}
