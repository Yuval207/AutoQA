import { Project } from '../api/types';

export function getProjectPort(project: Project): number {
  return project.environment?.port ?? project.port ?? 3000;
}

export function getProjectFramework(project: Project): string {
  if (project.detectedFramework) return project.detectedFramework;
  const rawAnalysis = project.repository?.analysisResult;
  if (rawAnalysis) {
    try {
      const parsed = JSON.parse(rawAnalysis);
      const services = parsed?.architectureAnalysis?.services || parsed?.detectedServices;
      if (Array.isArray(services) && services.length > 0) {
        const names = services
          .map((s: any) => s?.framework)
          .filter((f: unknown): f is string => typeof f === 'string' && f.trim().length > 0);
        if (names.length > 0) {
          return Array.from(new Set(names)).join(' + ');
        }
      }
      if (typeof parsed?.framework === 'string' && parsed.framework !== 'unknown') {
        return parsed.framework;
      }
      if (typeof parsed?.architecture === 'string' && parsed.architecture !== 'UNKNOWN') {
        return parsed.architecture;
      }
    } catch {
      // Ignore unparseable analysis JSON
    }
  }
  return project.projectType || 'Auto-detect';
}
