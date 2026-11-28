import { ActionExecutor, isHttpExpectation } from './executor.js';
import { ACTION_TYPES } from '../types.js';
import type { BugFinding, ExecutionResult, ExpectedOutcome, StepResult, TestAction, TestCase } from '../types.js';

const supportedActions: ReadonlySet<string> = new Set(ACTION_TYPES);

function readPlan<T>(raw: string, label: string, valid: (item: unknown) => item is T): T[] {
  let items: unknown;
  try {
    items = JSON.parse(raw);
  } catch (error) {
    throw new Error(`The scenario's ${label} are not valid JSON. Review the test plan before running it again.`, { cause: error });
  }
  if (!Array.isArray(items) || !items.every(valid)) throw new Error(`The scenario has invalid ${label}. Review the test plan before running it again.`);
  return items;
}

export async function executeScenario(executor: ActionExecutor, test: TestCase): Promise<{ result: ExecutionResult; finding: BugFinding | null }> {
  const start = Date.now();
  const steps: StepResult[] = [];
  let actions: TestAction[];
  let outcomes: ExpectedOutcome[];
  const result = (status: ExecutionResult['status'], actualResult: string, errorMessage: string | null = null): ExecutionResult => ({
    status, actualResult, errorMessage, steps, startedAt: new Date(start).toISOString(),
    completedAt: new Date().toISOString(), durationMs: Date.now() - start,
  });
  try {
    actions = readPlan(test.actions, 'actions', (a): a is TestAction =>
      typeof a === 'object' && a !== null && 'type' in a && typeof a.type === 'string' && supportedActions.has(a.type)
      && (!('target' in a) || typeof a.target === 'string') && (!('value' in a) || typeof a.value === 'string')
      && (!('description' in a) || typeof a.description === 'string'));
    outcomes = readPlan(test.expectedOutcomes || '[]', 'expectations', (o): o is ExpectedOutcome =>
      typeof o === 'object' && o !== null && 'description' in o && typeof o.description === 'string'
      && (!('source' in o) || typeof o.source === 'string'));
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    return { result: result('ERROR', message, message), finding: null };
  }

  for (const [i, action] of actions.entries()) {
    const checkStatus = action.type === 'API_REQUEST' && outcomes.some(o => isHttpExpectation(o.description))
      && actions.slice(i + 1).every(a => a.type === 'SCREENSHOT');
    const step = await executor.executeAction(action, i + 1, test.executionId, checkStatus);
    steps.push(step);
    if (step.status !== 'PASSED') break;
  }
  if (steps.every(step => step.status === 'PASSED')) {
    steps.push(...await executor.executeAssertions(outcomes, steps.length + 1, test.executionId));
  }
  const last = steps.at(-1);
  if (!last || last.status === 'SKIPPED') {
    return { result: result('SKIPPED', last?.actualValue || 'No executable steps or expectations were supplied.'), finding: null };
  }
  if (last.status === 'PASSED') return { result: result('PASSED', last.actualValue ?? `${steps.length} steps completed.`), finding: null };

  const message = last.errorMessage || `Step ${last.stepIndex} did not complete.`;
  const isApi = last.actionType === 'API_REQUEST' || (last.actionType === 'ASSERTION'
    && actions.filter(a => a.type !== 'SCREENSHOT').at(-1)?.type === 'API_REQUEST');
  const finding: BugFinding = {
    executionId: test.executionId, title: `${test.scenarioName}: step ${last.stepIndex} failed`.slice(0, 500),
    description: message, severity: last.actionType === 'NAVIGATE' ? 'CRITICAL' : 'HIGH',
    category: isApi ? 'API_ERROR' : last.actionType.startsWith('ASSERT') ? 'FUNCTIONAL_REGRESSION' : 'UI_INTERACTION',
    featureName: test.featureName, scenarioName: test.scenarioName, failedStep: `Step ${last.stepIndex}: ${last.expectedValue}`,
    expectedBehaviour: last.expectedValue, actualBehaviour: last.actualValue,
    reproductionSteps: JSON.stringify(steps.map(s => s.expectedValue)), evidenceRefs: last.screenshotPath,
    consoleErrors: last.consoleLogs, networkErrors: last.networkErrors, rootCauseHypothesis: null,
    groupKey: `${test.featureName}:${last.actionType}:${last.actionTarget || ''}`.slice(0, 500),
  };
  return { result: result('FAILED', last.actualValue || message, message), finding };
}
