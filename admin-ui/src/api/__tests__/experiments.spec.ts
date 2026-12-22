import { describe, it, expect, vi, beforeEach } from 'vitest'

const patch = vi.fn()
vi.mock('../client', () => ({ default: { patch: (...args: unknown[]) => patch(...args) } }))

import { updateExperiment } from '../experiments'

describe('updateExperiment', () => {
  beforeEach(() => {
    patch.mockReset()
    patch.mockResolvedValue({ data: { success: true, message: 'updated', experiment: { id: 'exp-1' } } })
  })

  it('PATCHes /experiments/{id} with the request as the body', async () => {
    const result = await updateExperiment('exp-1', { name: 'New', trafficSplit: 0.4 })

    expect(patch).toHaveBeenCalledWith('/experiments/exp-1', { name: 'New', trafficSplit: 0.4 })
    expect(result.success).toBe(true)
    expect(result.experiment?.id).toBe('exp-1')
  })

  it('keeps null in the body, which clears the description and the collection', async () => {
    await updateExperiment('exp-1', { description: null, collection: null })

    const body = patch.mock.calls[0][1] as Record<string, unknown>
    expect(body).toEqual({ description: null, collection: null })
    expect('description' in body && body.description === null).toBe(true)
    expect(JSON.parse(JSON.stringify(body))).toEqual({ description: null, collection: null })
  })

  it('leaves out the fields it was not given', async () => {
    await updateExperiment('exp-1', { name: 'Only the name' })

    expect(Object.keys(patch.mock.calls[0][1] as object)).toEqual(['name'])
  })
})
