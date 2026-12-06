import * as fs from 'fs';
import * as path from 'path';
import { WorkerJob, ExecutionResult, BugFinding } from './types.js';

function loadRootEnv(): Record<string, string> {
  const loaded: Record<string, string> = {};
  const candidates = [
    path.resolve(process.cwd(), '.env'),
    path.resolve(process.cwd(), '../.env'),
  ];
  for (const envPath of candidates) {
    if (!fs.existsSync(envPath)) continue;
    try {
      const lines = fs.readFileSync(envPath, 'utf8').split(/\r?\n/);
      for (const rawLine of lines) {
        const line = rawLine.trim();
        if (!line || line.startsWith('#')) continue;
        const eq = line.indexOf('=');
        if (eq <= 0) continue;
        const key = line.slice(0, eq).trim();
        let val = line.slice(eq + 1).trim();
        if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
          val = val.slice(1, -1);
        }
        if (!(key in loaded)) {
          loaded[key] = val;
        }
      }
      break;
    } catch {
      // Ignore unreadable .env
    }
  }
  return loaded;
}

const fileEnv = loadRootEnv();
const API_URL = process.env.AUTOQA_API_URL || fileEnv.AUTOQA_API_URL || 'http://localhost:8081';
const WORKER_SECRET = process.env.AUTOQA_WORKER_SECRET || fileEnv.AUTOQA_WORKER_SECRET || 'dev-worker-secret-change-in-production';

async function apiRequest(apiPath: string, options: RequestInit = {}): Promise<Response> {
  const url = `${API_URL}${apiPath}`;
  const response = await fetch(url, {
    ...options,
    headers: {
      'Content-Type': 'application/json',
      'X-Worker-Secret': WORKER_SECRET,
      ...options.headers,
    },
  });
  return response;
}

export async function pollForJob(): Promise<WorkerJob | null> {
  try {
    const response = await apiRequest('/api/worker/poll');
    if (response.status === 204) return null;
    if (!response.ok) {
      console.error(`Poll failed: ${response.status}`);
      return null;
    }
    return await response.json() as WorkerJob;
  } catch (error) {
    console.error('Poll error:', error);
    return null;
  }
}

export async function updateRunStatus(
  runId: string,
  status: string,
  errorMessage?: string,
  startupLog?: string
): Promise<void> {
  await apiRequest(`/api/worker/runs/${runId}/status`, {
    method: 'POST',
    body: JSON.stringify({ status, errorMessage, startupLog }),
  });
}

export async function updateAppUrl(runId: string, appUrl: string): Promise<void> {
  await apiRequest(`/api/worker/runs/${runId}/app-url`, {
    method: 'POST',
    body: JSON.stringify({ appUrl }),
  });
}

export async function reportExecutionResult(
  executionId: string,
  result: ExecutionResult
): Promise<void> {
  await apiRequest(`/api/worker/executions/${executionId}/result`, {
    method: 'POST',
    body: JSON.stringify(result),
  });
}

export async function reportBugFinding(
  runId: string,
  finding: BugFinding
): Promise<void> {
  await apiRequest(`/api/worker/runs/${runId}/findings`, {
    method: 'POST',
    body: JSON.stringify(finding),
  });
}

export async function finalizeRun(runId: string): Promise<void> {
  await apiRequest(`/api/worker/runs/${runId}/finalize`, {
    method: 'POST',
  });
}
