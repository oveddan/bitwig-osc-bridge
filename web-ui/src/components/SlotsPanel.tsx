import { useEffect, useRef, useState } from 'react';
import { ApiError, putSlot, type Snapshot } from '../api';
import { useToast } from '../hooks/useToast';

interface Props {
  snapshot: Snapshot;
  slotFocused: number;
  onFocusChange: (index: number) => void;
  onRefetch: () => Promise<void>;
}

export function SlotsPanel({ snapshot, slotFocused, onFocusChange, onRefetch }: Props) {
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
        />
      ))}
    </div>
  );
}

function SlotRow({
  index,
  text,
  isFocused,
  onFocus,
  onBlur,
  onRefetch,
}: {
  index: number;
  text: string;
  isFocused: boolean;
  onFocus: () => void;
  onBlur: () => void;
  onRefetch: () => Promise<void>;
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

  return (
    <div>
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
