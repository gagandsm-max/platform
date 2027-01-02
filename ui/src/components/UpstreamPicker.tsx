import React, { useState } from 'react';
import { chosenUpstreams, upstreamChoices, type PollDeviceRecord } from '../platform/device-polling';

/**
 * Which device a device is reached through, with an optional second for a redundant pair.
 * Shown as text: choices exist only for the row being edited, so hundreds of rows stay cheap.
 */
export const UpstreamPicker: React.FC<{
  readonly device: PollDeviceRecord;
  readonly devices: readonly PollDeviceRecord[];
  readonly names: ReadonlyMap<string, string>;
  readonly upstreams: readonly string[];
  readonly disabled: boolean;
  readonly onSave: (next: readonly string[]) => Promise<boolean>;
}> = ({ device, devices, names, upstreams, disabled, onSave }) => {
  const [draft, setDraft] = useState<readonly string[] | null>(null);
  const [search, setSearch] = useState('');
  const nameOf = (id: string) => names.get(id) ?? 'A device not in this list';

  if (draft === null) {
    return (
      <>
        {upstreams.length === 0 ? 'None' : upstreams.map(nameOf).join(', ')}{' '}
        <button
          type="button"
          disabled={disabled}
          aria-label={`Change upstream of ${device.displayName}`}
          onClick={() => {
            setSearch('');
            setDraft(upstreams);
          }}
        >
          Change
        </button>
      </>
    );
  }

  const slots: readonly (0 | 1)[] = draft.length === 0 ? [0] : [0, 1];
  return (
    <>
      <input
        type="search"
        placeholder="Find a device"
        aria-label={`Find an upstream device for ${device.displayName}`}
        value={search}
        onChange={(event) => setSearch(event.target.value)}
      />
      {slots.map((slot) => (
        <select
          key={slot}
          aria-label={`${slot === 0 ? 'Upstream' : 'Second upstream'} device of ${device.displayName}`}
          disabled={disabled}
          value={draft[slot] ?? ''}
          onChange={(event) => setDraft(chosenUpstreams(draft, slot, event.target.value))}
        >
          <option value="">{slot === 0 ? 'None' : 'No second'}</option>
          {upstreamChoices(devices, device.entityId, draft, slot, search).map((id) => (
            <option key={id} value={id}>
              {nameOf(id)}
            </option>
          ))}
        </select>
      ))}
      <button
        type="button"
        disabled={disabled}
        aria-label={`Save upstream of ${device.displayName}`}
        onClick={() => void onSave(draft).then((saved) => saved && setDraft(null))}
      >
        Save
      </button>
      <button type="button" disabled={disabled} onClick={() => setDraft(null)}>
        Cancel
      </button>
    </>
  );
};
