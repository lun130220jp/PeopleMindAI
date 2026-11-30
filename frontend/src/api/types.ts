export type RoleCode = 'EMPLOYEE' | 'MANAGER' | 'HR' | 'HR_MANAGER' | 'ADMIN' | 'REPORT_SCHEDULER';

export interface Identity {
  userId: string;
  tenantId: string;
  tenantCode: string;
  username: string;
  displayName: string;
  employeeId: string | null;
  roles: RoleCode[];
  permissions: string[];
}

export interface LoginResponse {
  accessToken: string;
  tokenType: string;
  expiresIn: number;
  user: Identity;
}

export type Classification = 'PUBLIC' | 'INTERNAL' | 'CONFIDENTIAL' | 'RESTRICTED';
export type Permission = 'READ' | 'WRITE' | 'MANAGE';

export interface KnowledgeBase {
  id: string;
  name: string;
  visibility: 'TENANT' | 'RESTRICTED';
  classification: Classification;
  description: string | null;
  permission: Permission;
  createdAt: string;
}

export interface DocumentVersion {
  id: string;
  versionNumber: number;
  status: string;
  errorCode: string | null;
  originalFilename: string;
  mimeType: string;
  sizeBytes: number;
  classification: Classification;
  language: string | null;
  pageCount: number | null;
  chunkCount: number | null;
  active: boolean;
  createdAt: string;
  indexedAt: string | null;
}

export interface DocumentItem {
  id: string;
  knowledgeBaseId: string;
  title: string;
  aclMode: 'INHERIT' | 'RESTRICTED';
  status: string;
  classification: Classification;
  activeVersionId: string | null;
  activeVersionNumber: number | null;
  permission: Permission;
  versions: DocumentVersion[];
  createdAt: string;
  updatedAt: string;
}

export interface Grant {
  id: string;
  principalType: 'USER' | 'ROLE' | 'GROUP' | 'TENANT_MEMBER';
  principalId: string | null;
  permission: Permission;
}

export interface Citation {
  documentId: string;
  documentVersionId: string;
  title: string;
  chunkIndex: number;
  pageNumber?: number | null;
  sectionPath?: string | null;
  sourceId?: string;
  versionNumber?: number;
}

export interface Conversation {
  id: string;
  title: string;
  createdAt: string;
  updatedAt: string;
  expiresAt: string;
}

export interface ChatMessage {
  id: string;
  role: 'USER' | 'ASSISTANT';
  content: string;
  hidden: boolean;
  citations: Citation[];
  createdAt: string;
}

export interface ChunkSource {
  documentId: string;
  documentTitle: string;
  versionId: string;
  versionNumber: number;
  chunkIndex: number;
  pageNumber: number | null;
  sectionPath: string | null;
  language: string | null;
  text: string;
}

export type JobStatus =
  | 'QUEUED'
  | 'RUNNING'
  | 'WAITING_USER_CONFIRMATION'
  | 'WAITING_APPROVAL'
  | 'RESUMING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'EXPIRED';

export const ACTIVE_JOB_STATUSES: JobStatus[] = [
  'QUEUED',
  'RUNNING',
  'WAITING_USER_CONFIRMATION',
  'WAITING_APPROVAL',
  'RESUMING',
];

export interface AgentJob {
  id: string;
  jobType: 'HR_AGENT' | 'REPORT_AGENT';
  status: JobStatus;
  intent: string | null;
  resultRef: string | null;
  errorCode: string | null;
  result?: unknown;
  waitExpiresAt: string | null;
  createdAt: string;
  updatedAt: string;
  traceId: string | null;
}

export interface LeaveBalance {
  year: number;
  entitlementDays: number;
  approvedDays: number;
  reservedDays: number;
  availableDays: number;
  version: number;
}

export interface LeaveRequest {
  id: string;
  employeeId: string;
  employeeName: string;
  leaveType: string;
  startDate: string;
  endDate: string;
  workingDays: number;
  status: 'DRAFT' | 'PENDING_APPROVAL' | 'APPROVED' | 'REJECTED' | 'CANCELLED';
  decisionReason: string | null;
  version: number;
}

export interface LeaveValidation {
  valid: boolean;
  workingDays: number;
  availableDays: number | null;
  remainingDaysAfter: number | null;
  violations: string[];
}

export interface Approval {
  id: string;
  resourceType: 'LEAVE_REQUEST' | 'REPORT';
  resourceId: string;
  resourceVersion: number;
  requestedBy: string;
  summary: string;
  status: 'PENDING' | 'APPROVED' | 'REJECTED' | 'EXPIRED' | 'CANCELLED';
  decisionAt: string | null;
  version: number;
}

export interface ReportListItem {
  id: string;
  templateCode: string;
  period: string;
  status: string;
  version: number;
  scopeType: 'TENANT' | 'DEPARTMENT';
  departmentId: string | null;
  origin: 'USER' | 'CHAT' | 'SCHEDULE';
  versionNumber: number;
  pdfAvailable: boolean;
  createdAt: string;
}

export interface PeriodMetrics {
  headcount: number;
  newJoiners: number;
  departures: number;
  netChange: number;
  leaveUsageDays: number;
}

export interface DepartmentMetrics {
  departmentId: string;
  departmentCode: string;
  departmentName: string;
  current: PeriodMetrics;
  previous: PeriodMetrics;
}

export interface ReportMetrics {
  current: PeriodMetrics;
  previous: PeriodMetrics;
  headcountGrowth: number | null;
  departmentBreakdown: DepartmentMetrics[];
}

export interface ReportView {
  reportId: string;
  templateCode: string;
  period: string;
  comparisonPeriod: string;
  scope: { type: 'TENANT' | 'DEPARTMENT'; departmentId: string | null; name?: string };
  status: string;
  version: number;
  origin?: string;
  jobId?: string | null;
  createdAt: string;
  failureReason?: string | null;
  versionNumber?: number | null;
  metricSnapshotId?: string | null;
  metricSnapshotChecksum?: string | null;
  metrics?: ReportMetrics | null;
  rendered?: { headline: string; keyFindings: string[]; risks: string[] } | null;
  sources?: { sourceType: string; sourceId: string; title?: string | null }[];
  approval?: { approvalId: string; status: string; approverDisplayName?: string | null; expiresAt?: string | null } | null;
  publishedAt?: string | null;
  pdfAvailable?: boolean;
}

export interface ReportScopes {
  tenant: boolean;
  departments: { id: string; code: string; name: string }[];
}

export interface NotificationItem {
  id: string;
  type: string;
  resourceType: 'LEAVE_REQUEST' | 'REPORT' | null;
  resourceId: string;
  title: string;
  readAt: string | null;
  createdAt: string;
}

export interface UserItem {
  id: string;
  username: string;
  displayName: string;
  enabled: boolean;
  roles: RoleCode[];
}

export interface Role {
  id: string;
  code: RoleCode;
  name: string;
}

export interface Group {
  id: string;
  name: string;
  memberCount: number;
}

export interface ModelPolicy {
  classification: Classification;
  allowedProvider: 'LOCAL' | 'LOCAL_OR_CLOUD';
  fallbackPolicy: 'DENY' | 'CLOUD_IF_ALLOWED';
  version: number;
  updatedAt: string | null;
}

export interface AuditLog {
  id: string;
  actorId: string | null;
  actorType: string;
  action: string;
  resourceType: string | null;
  resourceId: string | null;
  result: 'SUCCESS' | 'DENIED' | 'FAILURE';
  errorCode: string | null;
  traceId: string | null;
  createdAt: string;
}

export interface AuditSummary {
  days: number;
  total: number;
  byResult: Record<string, number>;
  topActions: { action: string; result: string; count: number }[];
}

export interface OutboxEvent {
  id: string;
  eventType: string;
  aggregateType: string;
  aggregateId: string;
  deliveryStatus: string;
  attemptCount: number;
  nextAttemptAt: string | null;
  lastErrorCode: string | null;
  createdAt: string;
  deliveredAt: string | null;
}
