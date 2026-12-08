export interface EnvYearRange {
  environment: string;
  dbCode: string;
  siteName: string;
  siteCode?: string;
  areaCode?: string;
  testerType?: string;
  parentGroup: string;
  regionGroup: string;
  processGroup: string;
  folder: string;
  startYear: number;
  endYear: number;
  active?: boolean;
}

export interface SearchBlock {
  year?: number;
  month?: number;
  lots?: string[];
}

export interface SearchCriteria {
  environment: string;
  blocks?: SearchBlock[];
  site?: string;
  area?: string;
  testerType?: string;
  years?: number[]; // Deprecated, but keeping for compatibility
  months?: number[]; // Deprecated
  lotIds?: string[]; // Deprecated
  maxResults?: number;
}

export interface SearchResult {
  /** Opaque, short-lived signed capability — the only field trusted for file access. */
  fileId?: string;
  /** Deprecated display-only path. Never submitted as the authoritative reference. */
  path: string;
  fullPath?: string;
  lotId: string;
  filename: string;
  year?: number;
  month?: number;
  sizeBytes?: number;
  userLotId?: string;
}

export interface SearchResponse {
  results: SearchResult[];
  totalFound: number;
  maxResults: number;
  displayLimit: number;
  limitExceeded: boolean;
  displayLimited: boolean;
}

export interface DownloadFilesRequest {
  /** Signed capabilities from search — preferred. */
  fileIds?: string[];
  /** @deprecated legacy absolute paths; validated server-side but do not use for new code. */
  paths?: string[];
}

export interface ReloadRequest {
  environment: string;
  site?: string;
  area?: string;
  testerType?: string;
  requester?: string;
  /** @deprecated legacy absolute paths; validated server-side. */
  filePaths?: string[];
  files?: { fileId?: string, path?: string, userLotId?: string }[];
}

export interface ReloadSession {
  id: string;
}

export interface ReloadStatus {
  sessionId: string;
  status: string;
  environment?: string;
  message?: string;
  requester?: string;
  createdAt?: string;
  updatedAt?: string;
  totalFiles?: number;
  completedFiles?: number;
  failedFiles?: number;
  filePaths?: string[]; // Kept for backward compatibility
  files?: { path: string, userLotId?: string }[];
}

export interface ReloadSessionEvent {
  id: number;
  sessionId: string;
  eventTime: string;
  eventType: string;
  message?: string;
  actor?: string;
  errorCode?: string;
}

export interface DashboardData {
  generatedAt: string;
  totalRequests: number;
  completed: number;
  failed: number;
  recentLots: string[];
  activeSessions: number;
  pendingFiles: number;
  stuckTimeoutMin: number;
}

export interface FileStatusItem {
  absPath: string;
  fileName: string;
  originalFileName?: string;
  userLotId?: string;
  /** Mirrors backend FileState.code() — keep in sync with the domain enum. */
  fileStatus: 'pending' | 'staging' | 'etl_complete' | 'exensio_loading' | 'completed' | 'unverified-exensio' | 'failed' | 'cancelled';
  errorReason?: string;
  resolvedPath?: string;
  destinationFolder?: string;
  processingDestination?: 'PRODUCTION' | 'SANDBOX' | null;
  createdAt?: string;
  resolvedAt?: string;
}

export interface EnvInfo {
  environment: string;
  cfgPath: string;
  inboxPath: string;
  fileCount: number;
  active: boolean;
  configSource?: string;
  logPath?: string;
}

export interface ArchiveLotDetail {
  lot: string;
  wafer?: string;
  filename?: string;
  year?: number;
  month?: number;
  archivePath?: string;
  status?: string;
  processingStatus?: string;
  environment?: string;
  error?: string;
  processedAt?: number;
}

export interface FileCoveragePoint {
  bucket: string;
  environment: string;
  total: number;
  done: number;
  enqueued: number;
  staged: number;
  failed: number;
}

export interface PreCheckBlock {
  year?: number;
  month?: number;
  lots: string[];
}

export interface ExensioPreCheckRequest {
  environment: string;
  lotIds: string[];
  blocks?: PreCheckBlock[];
}

export interface ExensioPreCheckRow {
  lotId: string;
  schemaName: string;  // e.g. "PRODUCTION", "SANDBOX", or "NOT FOUND"
}

export interface ExensioPreCheckResponse {
  lotsFound: string[];
  lotsNotFound: string[];
  rows: ExensioPreCheckRow[];
  error?: string;
}
