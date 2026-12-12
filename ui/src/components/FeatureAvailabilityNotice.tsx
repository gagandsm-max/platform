import React from 'react';
import { FEATURE_AVAILABILITY_LABEL, type FeatureStatus } from '../platform/feature-availability';

export const FeatureAvailabilityNotice: React.FC<{ status: FeatureStatus; headingLevel?: 2 | 3 }> = ({ status, headingLevel = 3 }) => {
  const Heading = headingLevel === 2 ? 'h2' : 'h3';
  return (
    <section
      className={`feature-availability feature-availability--${status.availability}`}
      data-availability={status.availability}
      aria-label={`${FEATURE_AVAILABILITY_LABEL[status.availability]}: ${status.title}`}
    >
      <span className={`feature-availability__badge feature-availability__badge--${status.availability}`}>
        {FEATURE_AVAILABILITY_LABEL[status.availability]}
      </span>
      <Heading className="feature-availability__title">{status.title}</Heading>
      <p className="feature-availability__detail">{status.detail}</p>
      {status.code ? <p className="feature-availability__code">Reference: <code>{status.code}</code></p> : null}
    </section>
  );
};
