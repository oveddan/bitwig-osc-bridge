import { useEffect, useRef, useState } from 'react';
import { ApiError, putOscTarget, type ChromatikParamsResponse, type Snapshot } from '../api';
import { useToast } from '../hooks/useToast';

interface Props {
  snapshot: Snapshot | null;
  paramsCache: ChromatikParamsResponse | 'unreachable' | null;
  onOscTargetSaved: () => Promise<void>;
}

export function StatusBar({ snapshot, paramsCache, onOscTargetSaved }: Props) {
  const { message, kind, toast } = useToast();
  const [editingTarget, setEditingTarget] = useState(false);
  const [restartBadge, setRestartBadge] = useState(false);
  const [host, setHost] = useState('');
  const [port, setPort] = useState('');
  const hostInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (editingTarget && hostInputRef.current) {
      hostInputRef.current.focus();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [editingTarget]);

  function startEditTarget() {
    if (!snapshot) return;
    setHost(snapshot.osc.host);
    setPort(String(snapshot.osc.port));
    setEditingTarget(true);
  }

  function stopEditTarget() {
    setEditingTarget(false);
  }

  async function saveTarget() {
    const trimmedHost = host.trim();
    const parsedPort = parseInt(port, 10);
    if (!trimmedHost || !Number.isFinite(parsedPort)) {
      toast('invalid host/port', 'err');
      return;
    }
    try {
      await putOscTarget(trimmedHost, parsedPort);
      stopEditTarget();
      setRestartBadge(true);
      toast('osc target saved', 'ok');
      await onOscTargetSaved();
    } catch (e) {
      toast('failed: ' + (e instanceof ApiError ? e.message : String(e)), 'err');
    }
  }

  let chromatikDotClass = 'dot grey';
  let chromatikLabel = 'chromatik: loading…';
  if (!snapshot || !snapshot.chromatikEnabled) {
    chromatikDotClass = 'dot grey';
    chromatikLabel = 'chromatik disabled';
  } else if (paramsCache && paramsCache !== 'unreachable' && paramsCache.count >= 0) {
    chromatikDotClass = 'dot green';
    chromatikLabel = 'chromatik: ' + paramsCache.count + ' params';
  } else if (paramsCache === 'unreachable') {
    chromatikDotClass = 'dot red';
    chromatikLabel = 'chromatik not running';
  }

  return (
    <div className="statusbar">
      <span className="statusbar__brand">
        OSC <span className="statusbar__brand-accent">Bridge</span>
      </span>
      <div className="stat">
        <span className="stat-label">target</span>
        {!editingTarget && (
          <span className="target-display" onClick={startEditTarget}>
            {snapshot ? `${snapshot.osc.host}:${snapshot.osc.port}` : '…'}
          </span>
        )}
        <span className={'target-edit' + (editingTarget ? ' is-visible' : '')}>
          <input
            ref={hostInputRef}
            className="host"
            placeholder="host"
            value={host}
            onChange={(e) => setHost(e.target.value)}
          />
          <span>:</span>
          <input
            className="port"
            placeholder="port"
            value={port}
            onChange={(e) => setPort(e.target.value)}
          />
          <button className="btn primary" onClick={saveTarget}>
            save
          </button>
          <button className="btn" onClick={stopEditTarget}>
            cancel
          </button>
        </span>
        <span className={'badge' + (restartBadge ? ' is-visible' : '')}>re-enable controller to apply</span>
      </div>
      <div className="stat">
        <span className="stat-label">sends</span>
        <span className="stat-value">{snapshot ? snapshot.osc.totalSends : 0}</span>
      </div>
      <div className="stat">
        <span className={chromatikDotClass}></span>
        <span>{chromatikLabel}</span>
      </div>
      <div className="spacer"></div>
      <div className={'toast' + (kind ? ' ' + kind : '')}>{message}</div>
    </div>
  );
}
