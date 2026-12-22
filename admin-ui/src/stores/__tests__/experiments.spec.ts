import { describe, it, expect, beforeEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import type { Experiment } from '@/types/api'
import type { AppError } from '@/composables/useApiError'

vi.mock('@/api/experiments', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/experiments')>()
  return { ...actual, updateExperiment: vi.fn() }
})

import * as experimentsApi from '@/api/experiments'
import { useExperimentsStore } from '../experiments'

const api = vi.mocked(experimentsApi)

function experiment(overrides: Partial<Experiment> = {}): Experiment {
  return {
    id: 'exp-1',
    name: 'Original',
    status: 'draft',
    baselineConfig: {},
    variantConfig: { topK: 5 },
    trafficSplit: 0.5,
    createdAt: '2026-01-01T00:00:00Z',
    ...overrides
  }
}

function httpError(statusCode: number, message: string, details?: Record<string, unknown>): AppError {
  return { code: statusCode === 409 ? 'CONFLICT' : 'VALIDATION_ERROR', message, statusCode, retryable: false, details }
}

describe('experiments store: updateExperiment', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    api.updateExperiment.mockReset()
  })

  it('replaces the experiment in the list with the server\'s version', async () => {
    const store = useExperimentsStore()
    store.experiments = [experiment(), experiment({ id: 'exp-2', name: 'Other' })]
    const updated = experiment({ name: 'Renamed' })
    api.updateExperiment.mockResolvedValue({ success: true, message: 'ok', experiment: updated })

    const result = await store.updateExperiment('exp-1', { name: 'Renamed' })

    expect(api.updateExperiment).toHaveBeenCalledWith('exp-1', { name: 'Renamed' })
    expect(result).toEqual(updated)
    expect(store.experiments.map((e) => e.name)).toEqual(['Renamed', 'Other'])
    expect(store.error).toBeNull()
    expect(store.loading).toBe(false)
  })

  it('shows the server\'s validation error and leaves the list alone (400)', async () => {
    const store = useExperimentsStore()
    store.experiments = [experiment()]
    api.updateExperiment.mockRejectedValue(httpError(400, 'trafficSplit must be between 0 and 1'))

    const result = await store.updateExperiment('exp-1', { trafficSplit: 2 })

    expect(result).toBeNull()
    expect(store.error).toBe('trafficSplit must be between 0 and 1')
    expect(store.experiments[0].name).toBe('Original')
  })

  it('shows the conflict and refreshes an experiment that is no longer a draft (409)', async () => {
    const store = useExperimentsStore()
    store.experiments = [experiment()]
    const running = experiment({ status: 'running' })
    api.updateExperiment.mockRejectedValue(
      httpError(409, "Cannot update experiment 'Original': it is running", { success: false, experiment: running })
    )

    const result = await store.updateExperiment('exp-1', { name: 'x' })

    expect(result).toBeNull()
    expect(store.error).toMatch(/it is running/)
    expect(store.experiments[0].status).toBe('running')
    expect(store.draftCount).toBe(0)
  })

  it('reports a 404 without touching the list', async () => {
    const store = useExperimentsStore()
    store.experiments = [experiment()]
    api.updateExperiment.mockRejectedValue(httpError(404, "Experiment 'exp-1' not found", { success: false }))

    expect(await store.updateExperiment('exp-1', { name: 'x' })).toBeNull()
    expect(store.error).toBe("Experiment 'exp-1' not found")
    expect(store.experiments).toHaveLength(1)
  })

  it('treats a success: false response as an error', async () => {
    const store = useExperimentsStore()
    api.updateExperiment.mockResolvedValue({ success: false, message: 'nope', experiment: null })

    expect(await store.updateExperiment('exp-1', { name: 'x' })).toBeNull()
    expect(store.error).toBe('nope')
  })

  it('clears the previous error on a new attempt', async () => {
    const store = useExperimentsStore()
    store.error = 'old'
    api.updateExperiment.mockResolvedValue({ success: true, message: 'ok', experiment: experiment() })

    await store.updateExperiment('exp-1', { name: 'x' })

    expect(store.error).toBeNull()
  })
})
