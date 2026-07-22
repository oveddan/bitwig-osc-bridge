import { useEffect, useRef, useState } from 'react';
import { ApiError, putSlot, type Snapshot } from '../api';
import { resolveCoord } from '../coord';
import { useToast } from '../hooks/useToast';

interface Props {
  snapshot: Snapshot;
  slotFocused: number;
  onFocusChange: (index: number) => void;
  onRefetch: () => Promise<void>;
  flashSlot: number | null;
  onFlashSlotDone: () => void;
}

export function SlotsPanel({ snapshot, slotFocused, onFocusChange, onRefetch, flashSlot, onFlashSlotDone }: Props) {
  return (
    <div className="slots-list">
      {snapshot.slots.map((text, i) => (
        <SlotRow
          key={i}
          index={i}
          text={text || ''}
          isFocused={slotFocused === i}
          onFocus={() => onFocusChange(i)}
          onBlur={() => onFocusChange(-1)}
          onRefetch={onRefetch}
          snapshot={snapshot}
          flash={flashSlot === i}
          onFlashDone={onFlashSlotDone}
        />
      ))}
    </div>
  );
}

// Split "coord /osc/address" into its two parts the same way the server
// parses slot text, for the readable resolved line.
function splitSlotText(text: string): { coord: string; address: string } | null {
  const trimmed = text.trim();
  if (!trimmed) return null;
  const idx = trimmed.search(/\s/);
  if (idx < 0) return { coord: trimmed, address: '' };
  return { coord: trimmed.slice(0, idx), address: trimmed.slice(idx + 1).trim() };
}

function SlotRow({
  index,
  text,
  isFocused,
  onFocus,
  onBlur,
  onRefetch,
  snapshot,
  flash,
  onFlashDone,
}: {
  index: number;
  text: string;
  isFocused: boolean;
  onFocus: () => void;
  onBlur: () => void;
  onRefetch: () => Promise<void>;
  snapshot: Snapshot;
  flash: boolean;
  onFlashDone: () => void;
}) {
  const { toast } = useToast();
  const [value, setValue] = useState(text);
  const [error, setError] = useState('');
  const originalRef = useRef(text);
  const inputRef = useRef<HTMLInputElement>(null);

  // Don't clobber the input while the user is editing it (isFocused). Once
  // blurred, resync to whatever the latest snapshot says.
  useEffect(() => {
    if (!isFocused) {
      setValue(text);
      originalRef.current = text;
      setError('');
    }
  }, [text, isFocused]);

  const dirty = value !== originalRef.current;

  async function commit() {
    if (value === originalRef.current) return;
    try {
      await putSlot(index + 1, value);
      setError('');
      toast('slot ' + (index + 1) + ' saved', 'ok');
      await onRefetch();
    } catch (e) {
      const message = e instanceof ApiError ? e.message : e instanceof Error ? e.message : String(e);
      setError(message);
    }
  }

  const parsed = splitSlotText(text);
  const resolved = parsed ? resolveCoord(snapshot, parsed.coord) : null;
  const addressTail = parsed ? parsed.address.slice(parsed.address.lastIndexOf('/') + 1) || parsed.address : '';

  return (
    <div
      className={'slot-row-wrap' + (flash ? ' flash' : '')}
      onAnimationEnd={flash ? onFlashDone : undefined}
    >
      {resolved ? (
        <div className={'slot-resolved' + (resolved.found ? '' : ' dim')}>
          {resolved.found ? (
            <>
              {resolved.label} <span className="slot-resolved-arrow">→</span> {addressTail}
            </>
          ) : (
            <>{parsed!.coord} (unresolved)</>
          )}
        </div>
      ) : null}
      <div className="slot-row">
        <span className="slot-idx">{index + 1}</span>
        <input
          ref={inputRef}
          type="text"
          className={(error ? 'error' : '') + (dirty ? ' dirty' : '')}
          value={value}
          onFocus={onFocus}
          onChange={(e) => {
            setValue(e.target.value);
            setError('');
          }}
          onKeyDown={(ev) => {
            if (ev.key === 'Enter') {
              inputRef.current?.blur();
            } else if (ev.key === 'Escape') {
              setValue(originalRef.current);
              inputRef.current?.blur();
            }
          }}
          onBlur={async () => {
            onBlur();
            await commit();
          }}
        />
      </div>
      {error ? <div className="slot-err">{error}</div> : null}
    </div>
  );
}
