import { describe, it, expect } from 'vitest'
import type { Experiment } from '@/types/api'
import {
  buildCreateRequest,
  buildExperimentPatch,
  cleanConfig,
  emptyExperimentForm,
  experimentToForm
} from '../experimentForm'

function draft(overrides: Partial<Experiment> = {}): Experiment {
  return {
    id: 'exp-1',
    name: 'Higher topK',
    description: 'Does a higher topK help?',
    status: 'draft',
    baselineConfig: {},
    variantConfig: { topK: 10, systemPrompt: 'Be brief' },
    trafficSplit: 0.3,
    collection: 'docs',
    createdAt: '2026-01-01T00:00:00Z',
    ...overrides
  }
}

describe('cleanConfig', () => {
  it('drops blank settings but keeps 0 and false-like values', () => {
    expect(
      cleanConfig({ topK: '' as unknown as number, llmTemperature: 0, reranking: null, fusionStrategy: undefined, rrfK: 60 })
    ).toEqual({ llmTemperature: 0, rrfK: 60 })
  })

  it('treats a missing config as empty', () => {
    expect(cleanConfig(undefined)).toEqual({})
  })
})

describe('buildCreateRequest', () => {
  it('leaves out blank optional fields and never sends a baseline', () => {
    expect(buildCreateRequest({ ...emptyExperimentForm(), name: 'T', variantConfig: { topK: '' as unknown as number } })).toEqual({
      name: 'T',
      variantConfig: {},
      trafficSplit: 0.5
    })
  })

  it('sends description, collection and the variant settings', () => {
    const form = { ...emptyExperimentForm(), name: 'T', description: 'd', collection: 'docs', variantConfig: { topK: 8 } }
    expect(buildCreateRequest(form)).toEqual({
      name: 'T',
      description: 'd',
      collection: 'docs',
      variantConfig: { topK: 8 },
      trafficSplit: 0.5
    })
  })
})

describe('buildExperimentPatch', () => {
  it('is empty when nothing changed', () => {
    const exp = draft()
    expect(buildExperimentPatch(exp, experimentToForm(exp))).toEqual({})
  })

  it('sends only the changed fields', () => {
    const exp = draft()
    const form = { ...experimentToForm(exp), name: '  Renamed  ', trafficSplit: 0.6 }
    expect(buildExperimentPatch(exp, form)).toEqual({ name: 'Renamed', trafficSplit: 0.6 })
  })

  it('sends null to clear the description and the collection', () => {
    const exp = draft()
    const form = { ...experimentToForm(exp), description: '', collection: null }
    expect(buildExperimentPatch(exp, form)).toEqual({ description: null, collection: null })
  })

  it('does not clear (or send) a description that was already empty', () => {
    const exp = draft({ description: null, collection: undefined })
    expect(buildExperimentPatch(exp, experimentToForm(exp))).toEqual({})
  })

  it('sets a description on an experiment that had none', () => {
    const exp = draft({ description: null })
    expect(buildExperimentPatch(exp, { ...experimentToForm(exp), description: 'now described' })).toEqual({
      description: 'now described'
    })
  })

  it('sends the whole variant config, without a setting that was cleared', () => {
    const exp = draft({ variantConfig: { topK: 10, systemPrompt: 'Be brief', rrfK: 60 } })
    const form = experimentToForm(exp)
    form.variantConfig.systemPrompt = null // a cleared field
    form.variantConfig.topK = 12
    // rrfK is not in the dialog but is kept: the server replaces the config as a whole
    expect(buildExperimentPatch(exp, form)).toEqual({ variantConfig: { topK: 12, rrfK: 60 } })
  })

  it('ignores a blank setting that was blank already', () => {
    const exp = draft({ variantConfig: { topK: 10, reranking: null } })
    expect(buildExperimentPatch(exp, experimentToForm(exp))).toEqual({})
  })

  it('never includes the baseline config', () => {
    const exp = draft({ baselineConfig: { topK: 3 } })
    expect(buildExperimentPatch(exp, { ...experimentToForm(exp), name: 'x' })).not.toHaveProperty('baselineConfig')
  })

  it('does not copy the experiment: editing the form leaves it untouched', () => {
    const exp = draft()
    const form = experimentToForm(exp)
    form.variantConfig.topK = 99
    expect(exp.variantConfig.topK).toBe(10)
  })
})
