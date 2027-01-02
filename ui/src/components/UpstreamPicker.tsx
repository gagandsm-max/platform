import React from 'react';
import { chosenUpstreams, type PollDeviceRecord } from '../platform/device-polling';

/** Which device a device is reached through, with an optional second for a redundant pair. */
export const UpstreamPicker: React.FC<{
  readonly device: PollDeviceRecord;
  readonly devices: readonly PollDeviceRecord[];
  readonly upstreams: readonly string[];
  readonly disabled: boolean;
  readonly onChange: (next: readonly string[]) => void;
}> = ({ device, devices, upstreams, disabled, onChange }) => {
  const slots: readonly (0 | 1)[] = upstreams.length === 0 ? [0] : [0, 1];
  return (
    <>
      {slots.map((slot) => (
        <select
          key={slot}
          aria-label={`${slot === 0 ? 'Upstream' : 'Second upstream'} device of ${device.displayName}`}
          disabled={disabled}
          value={upstreams[slot] ?? ''}
          onChange={(event) => onChange(chosenUpstreams(upstreams, slot, event.target.value))}
        >
          <option value="">{slot === 0 ? 'None' : 'No second'}</option>
          {devices
            .filter((other) => other.entityId !== device.entityId && other.entityId !== upstreams[slot === 0 ? 1 : 0])
            .map((other) => (
              <option key={other.entityId} value={other.entityId}>
                {other.displayName}
              </option>
            ))}
        </select>
      ))}
    </>
  );
};
