import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ApiError,
  bindParam as apiBindParam,
  delay,
  fetchChromatikParams,
  fetchState,
  type ChromatikParamsResponse,
  type Snapshot,
} from './api';
import { resolveCoord } from './coord';
import { StatusBar } from './components/StatusBar';
import { BitwigPanel } from './components/BitwigPanel';
import { SlotsPanel } from './components/SlotsPanel';
import { ChromatikTree } from './components/ChromatikTree';
import { ToastContext, useToastState } from './hooks/useToast';

export default function App() {
  const toastApi = useToastState();
  const { toast } = toastApi;

  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [selectedCoord, setSelectedCoord] = useState<string | null>(null);
  const [slotFocused, setSlotFocused] = useState(-1);
  const [flashCoord, setFlashCoord] = useState<string | null>(null);
  const [flashSlot, setFlashSlot] = useState<number | null>(null);
  const [paramsCache, setParamsCache] = useState<ChromatikParamsResponse | 'unreachable' | null>(null);

  // Kept in a ref too so the poll loop (set up once) always sees the latest
  // value without re-subscribing.
  const slotFocusedRef = useRef(slotFocused);
  slotFocusedRef.current = slotFocused;

  const loadState = useCallback(async () => {
    try {
      const s = await fetchState();
      setSnapshot(s);
    } catch (e) {
      toast('failed to load state: ' + (e instanceof Error ? e.message : String(e)), 'err');
    }
  }, [toast]);

  const refetchStateSoon = useCallback(async () => {
    await delay(400);
    await loadState();
  }, [loadState]);

  const loadChromatikParams = useCallback(
    async (currentSnapshot: Snapshot | null) => {
      if (!currentSnapshot || !currentSnapshot.chromatikEnabled) return;
      setParamsCache(null);
      try {
        const data = await fetchChromatikParams();
        setParamsCache(data);
      } catch (e) {
        if (e instanceof ApiError && e.status === 503) {
          setParamsCache('unreachable');
        } else if (e instanceof ApiError && e.status === 403) {
          setParamsCache(null);
        } else {
          setParamsCache(null);
          toast('failed to load params: ' + (e instanceof Error ? e.message : String(e)), 'err');
        }
      }
    },
    [toast],
  );

  // ------------------------------------------------------------ init + poll

  useEffect(() => {
    let cancelled = false;
    (async () => {
      await loadState();
      // Read the snapshot back out via fetchState's own call chain isn't
      // possible here, so we rely on a follow-up effect below to trigger the
      // first chromatik param load once the snapshot exists.
      if (cancelled) return;
    })();
    return () => {
      cancelled = true;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const chromatikLoadedRef = useRef(false);
  useEffect(() => {
    if (snapshot && !chromatikLoadedRef.current) {
      chromatikLoadedRef.current = true;
      void loadChromatikParams(snapshot);
    }
  }, [snapshot, loadChromatikParams]);

  useEffect(() => {
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout>;
    async function pollLoop() {
      if (slotFocusedRef.current === -1) {
        await loadState();
      }
      if (!cancelled) {
        timer = setTimeout(pollLoop, 2000);
      }
    }
    timer = setTimeout(pollLoop, 2000);
    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [loadState]);

  // ------------------------------------------------------------ actions

  const selectRemote = useCallback((coord: string) => {
    setSelectedCoord((prev) => (prev === coord ? null : coord));
  }, []);

  const clearSelection = useCallback(() => setSelectedCoord(null), []);

  const bindParam = useCallback(
    async (oscAddress: string) => {
      if (!selectedCoord) {
        toast('select a Bitwig knob first (Probes or Browse)', 'err');
        return;
      }
      const coord = selectedCoord;
      try {
        const { slot } = await apiBindParam(coord, oscAddress);
        toast('bound ' + coord + ' → ' + oscAddress, 'ok');
        setFlashCoord(coord);
        setFlashSlot(slot - 1);
        await refetchStateSoon();
      } catch (e) {
        if (e instanceof ApiError && e.status === 409) {
          toast('all mapping slots are full', 'err');
        } else {
          toast('bind failed: ' + (e instanceof Error ? e.message : String(e)), 'err');
        }
      }
    },
    [selectedCoord, toast, refetchStateSoon],
  );

  const selectedCoordLabel = useMemo(() => {
    if (!selectedCoord) return null;
    const resolved = resolveCoord(snapshot, selectedCoord);
    return resolved.found ? resolved.label : null;
  }, [snapshot, selectedCoord]);

  if (!snapshot) {
    return (
      <ToastContext.Provider value={toastApi}>
        <StatusBar snapshot={null} paramsCache={paramsCache} onOscTargetSaved={refetchStateSoon} />
      </ToastContext.Provider>
    );
  }

  return (
    <ToastContext.Provider value={toastApi}>
      <StatusBar snapshot={snapshot} paramsCache={paramsCache} onOscTargetSaved={refetchStateSoon} />
      <div className="layout">
        <div className="col col-bitwig">
          <div className="card">
            <BitwigPanel
              snapshot={snapshot}
              selectedCoord={selectedCoord}
              flashCoord={flashCoord}
              onFlashDone={() => setFlashCoord(null)}
              onSelect={selectRemote}
              onRefetch={refetchStateSoon}
            />
          </div>
        </div>

        <div className="col col-aside">
          <div className="card card-slots">
            <div className="panel-head">
              <h2>Mapping Slots</h2>
            </div>
            <div className="hint">
              coord syntax: <code>t1.k1</code> or <code>t1.d1.k1</code> for device remotes, <code>p1.k1</code> for
              probes — add an optional page segment for remote pages 2+, e.g. <code>t1.d1.p2.k1</code> (page 1 may
              omit <code>.p1</code>)
            </div>
            <div className="panel-body">
              <SlotsPanel
                snapshot={snapshot}
                slotFocused={slotFocused}
                onFocusChange={setSlotFocused}
                onRefetch={refetchStateSoon}
                flashSlot={flashSlot}
                onFlashSlotDone={() => setFlashSlot(null)}
              />
            </div>
          </div>
          <div className={'card card-chromatik' + (snapshot.chromatikEnabled ? '' : ' is-hidden')}>
            <ChromatikTree
              chromatikEnabled={snapshot.chromatikEnabled}
              paramsCache={paramsCache}
              onRefresh={() => loadChromatikParams(snapshot)}
              onBindParam={bindParam}
              selectedCoord={selectedCoord}
              selectedCoordLabel={selectedCoordLabel}
              onClearSelection={clearSelection}
            />
          </div>
        </div>
      </div>
    </ToastContext.Provider>
  );
}
