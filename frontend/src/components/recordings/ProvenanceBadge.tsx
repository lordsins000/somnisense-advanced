import { AlertTriangle, Database } from 'lucide-react';
import type { CohortOrigin } from '@/types/api';
import { Badge } from '@/components/ui';

export interface ProvenanceBadgeProps {
  cohortOrigin: CohortOrigin;
  showCohortTag?: boolean;
}

export function ProvenanceBadge({ cohortOrigin, showCohortTag = true }: ProvenanceBadgeProps) {
  const isSynthetic = cohortOrigin === 'SYNTHETIC_SIM';

  return (
    <span className="inline-flex flex-wrap items-center gap-1.5">
      {isSynthetic ? (
        <Badge variant="warning" icon={<AlertTriangle className="size-3.5" />}>
          SYNTHETIC FIXTURE — NON-CLINICAL TEST DATA
        </Badge>
      ) : (
        <Badge variant="info" icon={<Database className="size-3.5" />}>
          REAL RECORDING — NON-CLINICAL PROTOTYPE
        </Badge>
      )}
      {showCohortTag && (
        <Badge variant="neutral" mono>
          {cohortOrigin}
        </Badge>
      )}
    </span>
  );
}
