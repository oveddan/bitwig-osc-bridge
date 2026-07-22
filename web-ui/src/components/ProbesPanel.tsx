import { useEffect, useRef, useState, type MouseEvent } from 'react';
import { ApiError, captureProbe, putSlot, releaseProbe, setProbePage, type Probe, type Snapshot } from '../api';
import { slotIndexForCoord } from '../coord';
import { useToast } from '../hooks/useToast';

interface Props {
  snapshot: Snapshot;
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onRefetch: () => Promise<void>;
}

export function ProbesPanel({ snapshot, selectedCoord, flashCoord, onFlashDone, onSelect, onRefetch }: Props) {
  const probes = snapshot.probes ?? [];
  const noProbesAvailable = probes.length === 0;

  const pinnedProbes = probes.filter((p) => p.pinned);
  const firstUnpinned = probes.find((p) => !p.pinned) ?? null;
  const allPinned = !noProbesAvailable && firstUnpinned === null;

  return (
    <>
      {noProbesAvailable ? null : (
        <div className="hint">
          select a probe knob, then click a Chromatik param to bind it
          <div className="probe-explainer">
            Probes fill the lowest free slot; the pN number is stable and is what your mappings reference.
          </div>
        </div>
      )}
      <div className="panel-body">
        {noProbesAvailable ? (
          <div className="empty-msg">Probes require a newer OSC Bridge extension build.</div>
        ) : (
          <>
            <ProbeCaptureHead probe={firstUnpinned} allPinned={allPinned} onRefetch={onRefetch} />
            <div className="probes-grid">
              {pinnedProbes.map((probe) => (
                <ProbeCard
                  key={probe.index}
                  probe={probe}
                  snapshot={snapshot}
                  selectedCoord={selectedCoord}
                  flashCoord={flashCoord}
                  onFlashDone={onFlashDone}
                  onSelect={onSelect}
                  onRefetch={onRefetch}
                />
              ))}
            </div>
          </>
        )}
      </div>
    </>
  );
}

function ProbeCaptureHead({
  probe,
  allPinned,
  onRefetch,
}: {
  probe: Probe | null;
  allPinned: boolean;
  onRefetch: () => Promise<void>;
}) {
  const { toast } = useToast();

  async function capture() {
    if (!probe) return;
    try {
      await captureProbe(probe.index);
      toast('probe ' + probe.index + ' captured', 'ok');
      await onRefetch();
    } catch (e) {
      toast('capture failed: ' + (e instanceof ApiError ? e.message : String(e)), 'err');
    }
  }

  const breadcrumb = probe
    ? [probe.trackName, probe.chainName, probe.deviceName].filter(Boolean).join(' ▸ ')
    : '';

  const disabled = allPinned || !probe || !breadcrumb;

  return (
    <div className="probe-capture-head">
      <span className="probe-breadcrumb">{breadcrumb || 'Select a device in Bitwig'}</span>
      <button className="btn primary" onClick={capture} disabled={disabled}>
        capture
      </button>
      {allPinned ? <div className="hint probe-hint">All 8 probes in use</div> : null}
    </div>
  );
}

function ProbeCard({
  probe,
  snapshot,
  selectedCoord,
  flashCoord,
  onFlashDone,
  onSelect,
  onRefetch,
}: {
  probe: Probe;
  snapshot: Snapshot;
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onRefetch: () => Promise<void>;
}) {
  const { toast } = useToast();
  const [pendingPageIndex, setPendingPageIndex] = useState<number | null>(null);
  const pendingTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  useEffect(() => {
    if (pendingPageIndex !== null && probe.pageIndex === pendingPageIndex) {
      setPendingPageIndex(null);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [probe.pageIndex]);

  useEffect(() => {
    return () => clearTimeout(pendingTimerRef.current);
  }, []);

  async function release() {
    try {
      await releaseProbe(probe.index);
      toast('probe ' + probe.index + ' released', 'ok');
      await onRefetch();
    } catch (e) {
      toast('release failed: ' + (e instanceof ApiError ? e.message : String(e)), 'err');
    }
  }

  async function onPageChange(pageIndex: number) {
    setPendingPageIndex(pageIndex);
    clearTimeout(pendingTimerRef.current);
    pendingTimerRef.current = setTimeout(() => setPendingPageIndex(null), 5000);
    try {
      await setProbePage(probe.index, pageIndex);
      await onRefetch();
    } catch (e) {
      setPendingPageIndex(null);
      toast('page change failed: ' + (e instanceof ApiError ? e.message : String(e)), 'err');
    }
  }

  const breadcrumb = [probe.trackName, probe.chainName, probe.deviceName].filter(Boolean).join(' ▸ ');

  return (
    <div className="probe-card">
      <div className="probe-head">
        <span className="probe-idx">{`p${probe.index}`}</span>
        <span className="probe-breadcrumb">{breadcrumb || '—'}</span>
        <button className="btn" onClick={release}>
          release
        </button>
      </div>
      {!probe.deviceExists ? (
        <div className="badge is-visible probe-missing">Device missing — re-capture</div>
      ) : null}
      <div className="probe-page-row">
        <span>page</span>
        <select
          value={pendingPageIndex ?? probe.pageIndex}
          onChange={(e) => onPageChange(Number(e.target.value))}
        >
          {probe.pageNames.map((name, i) => (
            <option key={i} value={i}>
              {name || `page ${i + 1}`}
            </option>
          ))}
        </select>
      </div>
      <div className="probe-knobs">
        {probe.knobs.map((knob, k) => {
          const coord = `p${probe.index}.k${k + 1}`;
          return (
            <ProbeKnobRow
              key={coord}
              coord={coord}
              knob={knob}
              snapshot={snapshot}
              selected={coord === selectedCoord}
              flash={coord === flashCoord}
              onFlashDone={onFlashDone}
              onSelect={onSelect}
              onRefetch={onRefetch}
            />
          );
        })}
      </div>
    </div>
  );
}

function ProbeKnobRow({
  coord,
  knob,
  snapshot,
  selected,
  flash,
  onFlashDone,
  onSelect,
  onRefetch,
}: {
  coord: string;
  knob: Probe['knobs'][number];
  snapshot: Snapshot;
  selected: boolean;
  flash: boolean;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onRefetch: () => Promise<void>;
}) {
  const { toast } = useToast();

  async function clearBinding(ev: MouseEvent) {
    ev.stopPropagation();
    const idx = slotIndexForCoord(snapshot, coord);
    if (idx < 0) {
      toast('no slot found for ' + coord, 'err');
      return;
    }
    try {
      await putSlot(idx + 1, '');
      toast('cleared ' + coord, 'ok');
      await onRefetch();
    } catch (e) {
      toast('clear failed: ' + (e instanceof ApiError ? e.message : String(e)), 'err');
    }
  }

  const className = [
    'probe-knob-row',
    selected ? 'selected' : '',
    flash ? 'flash' : '',
    !knob.exists ? 'dim' : '',
  ]
    .filter(Boolean)
    .join(' ');

  return (
    <div
      className={className}
      onAnimationEnd={flash ? onFlashDone : undefined}
      onClick={(ev) => {
        if ((ev.target as HTMLElement).closest('.clear-btn')) return;
        onSelect(coord);
      }}
    >
      <span className="probe-knob-name">{knob.name || `knob ${coord.split('.k')[1]}`}</span>
      <span className="probe-knob-bound">
        {knob.boundPath ? (
          <span className="bound-chip" title={knob.boundPath}>
            {knob.boundPath}
          </span>
        ) : (
          <span className="bound-empty">—</span>
        )}
      </span>
      {knob.boundPath ? (
        <button className="clear-btn" title="clear binding" onClick={clearBinding}>
          ✕
        </button>
      ) : null}
    </div>
  );
}
