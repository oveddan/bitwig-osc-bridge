import { useMemo, useState } from 'react';
import { ApiError, putSlot, type Remote, type Snapshot } from '../api';
import { useToast } from '../hooks/useToast';

interface Props {
  snapshot: Snapshot;
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onRefetch: () => Promise<void>;
}

const TRACK_REMOTE_KEY = ' track-remote';

function slotIndexForCoord(snapshot: Snapshot, coord: string): number {
  for (let i = 0; i < snapshot.slots.length; i++) {
    const text = snapshot.slots[i] || '';
    const firstToken = text.trim().split(/\s+/)[0];
    if (firstToken === coord) return i;
  }
  return -1;
}

export function RemotesPanel({ snapshot, selectedCoord, flashCoord, onFlashDone, onSelect, onRefetch }: Props) {
  const { toast } = useToast();
  const [filter, setFilter] = useState('');

  const groups = useMemo(() => {
    const f = filter.trim().toLowerCase();
    const byTrack = new Map<string, Map<string, Remote[]>>();
    for (const r of snapshot.remotes) {
      if (f) {
        const hay = [r.coord, r.trackName, r.deviceName, r.pageName, r.knobName, r.boundPath]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        if (!hay.includes(f)) continue;
      }
      if (!byTrack.has(r.trackName)) byTrack.set(r.trackName, new Map());
      const devMap = byTrack.get(r.trackName)!;
      const devKey = r.deviceName == null ? TRACK_REMOTE_KEY : r.deviceName;
      if (!devMap.has(devKey)) devMap.set(devKey, []);
      devMap.get(devKey)!.push(r);
    }
    return byTrack;
  }, [snapshot.remotes, filter]);

  async function clearBinding(coord: string) {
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

  const hint = selectedCoord
    ? `selected ${selectedCoord} — click a Chromatik param to bind`
    : 'select a remote, then click a Chromatik param to bind it';

  return (
    <>
      <div className="panel-head">
        <h2>Bitwig Remotes</h2>
        <input
          className="filter"
          placeholder="filter remotes…"
          value={filter}
          onChange={(e) => setFilter(e.target.value)}
        />
      </div>
      <div className="hint">{hint}</div>
      <div className="panel-body">
        <table className="remotes-table">
          <tbody>
            {Array.from(groups.entries()).map(([trackName, devMap]) => (
              <GroupRows
                key={trackName}
                trackName={trackName}
                devMap={devMap}
                selectedCoord={selectedCoord}
                flashCoord={flashCoord}
                onFlashDone={onFlashDone}
                onSelect={onSelect}
                onClear={clearBinding}
              />
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}

function GroupRows({
  trackName,
  devMap,
  selectedCoord,
  flashCoord,
  onFlashDone,
  onSelect,
  onClear,
}: {
  trackName: string;
  devMap: Map<string, Remote[]>;
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onClear: (coord: string) => void;
}) {
  return (
    <>
      <tr>
        <td colSpan={4} className="group-head">
          {trackName}
        </td>
      </tr>
      {Array.from(devMap.entries()).map(([devKey, remotes]) => (
        <DeviceRows
          key={devKey}
          devKey={devKey}
          remotes={remotes}
          selectedCoord={selectedCoord}
          flashCoord={flashCoord}
          onFlashDone={onFlashDone}
          onSelect={onSelect}
          onClear={onClear}
        />
      ))}
    </>
  );
}

function DeviceRows({
  devKey,
  remotes,
  selectedCoord,
  flashCoord,
  onFlashDone,
  onSelect,
  onClear,
}: {
  devKey: string;
  remotes: Remote[];
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onClear: (coord: string) => void;
}) {
  const devLabel = devKey === TRACK_REMOTE_KEY ? 'track remote' : devKey;
  const distinctPages = new Set(remotes.map((r) => r.pageIndex));
  const multiPage = distinctPages.size > 1;

  const pageGroups = useMemo(() => {
    const map = new Map<number, Remote[]>();
    for (const r of remotes) {
      if (!map.has(r.pageIndex)) map.set(r.pageIndex, []);
      map.get(r.pageIndex)!.push(r);
    }
    return map;
  }, [remotes]);

  return (
    <>
      <tr>
        <td colSpan={4} className="device-head">
          {devLabel}
        </td>
      </tr>
      {multiPage
        ? Array.from(pageGroups.entries()).map(([pageIndex, pageRemotes]) => (
            <PageRows
              key={pageIndex}
              pageIndex={pageIndex}
              pageName={pageRemotes[0]?.pageName ?? ''}
              remotes={pageRemotes}
              selectedCoord={selectedCoord}
              flashCoord={flashCoord}
              onFlashDone={onFlashDone}
              onSelect={onSelect}
              onClear={onClear}
            />
          ))
        : remotes.map((r) => (
            <RemoteRow
              key={r.coord}
              remote={r}
              selected={r.coord === selectedCoord}
              flash={r.coord === flashCoord}
              onFlashDone={onFlashDone}
              onSelect={onSelect}
              onClear={onClear}
            />
          ))}
    </>
  );
}

function PageRows({
  pageIndex,
  pageName,
  remotes,
  selectedCoord,
  flashCoord,
  onFlashDone,
  onSelect,
  onClear,
}: {
  pageIndex: number;
  pageName: string;
  remotes: Remote[];
  selectedCoord: string | null;
  flashCoord: string | null;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onClear: (coord: string) => void;
}) {
  const label = pageName || `Page ${pageIndex}`;
  return (
    <>
      <tr>
        <td colSpan={4} className="page-head">
          {label}
        </td>
      </tr>
      {remotes.map((r) => (
        <RemoteRow
          key={r.coord}
          remote={r}
          selected={r.coord === selectedCoord}
          flash={r.coord === flashCoord}
          onFlashDone={onFlashDone}
          onSelect={onSelect}
          onClear={onClear}
        />
      ))}
    </>
  );
}

function RemoteRow({
  remote,
  selected,
  flash,
  onFlashDone,
  onSelect,
  onClear,
}: {
  remote: Remote;
  selected: boolean;
  flash: boolean;
  onFlashDone: () => void;
  onSelect: (coord: string) => void;
  onClear: (coord: string) => void;
}) {
  const className = ['remote-row', selected ? 'selected' : '', flash ? 'flash' : ''].filter(Boolean).join(' ');
  return (
    <tr
      className={className}
      onAnimationEnd={flash ? onFlashDone : undefined}
      onClick={(ev) => {
        if ((ev.target as HTMLElement).closest('.clear-btn')) return;
        onSelect(remote.coord);
      }}
    >
      <td className="cell-coord">{remote.coord}</td>
      <td className="cell-knob">{remote.knobName}</td>
      <td className="cell-bound">
        {remote.boundPath ? (
          <span className="bound-chip" title={remote.boundPath}>
            {remote.boundPath}
          </span>
        ) : (
          <span className="bound-empty">—</span>
        )}
      </td>
      <td className="cell-clear">
        {remote.boundPath ? (
          <button
            className="clear-btn"
            title="clear binding"
            onClick={(ev) => {
              ev.stopPropagation();
              onClear(remote.coord);
            }}
          >
            ✕
          </button>
        ) : null}
      </td>
    </tr>
  );
}
