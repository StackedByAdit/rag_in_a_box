import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { setActivePinia, createPinia } from 'pinia'
import type { Experiment } from '@/types/api'
import type { AppError } from '@/composables/useApiError'

vi.mock('@/api/experiments', () => ({
  listExperiments: vi.fn(),
  getRunningExperiment: vi.fn(),
  updateExperiment: vi.fn(),
  createExperiment: vi.fn()
}))

import * as experimentsApi from '@/api/experiments'
import Experiments from '../Experiments.vue'

const api = vi.mocked(experimentsApi)

function experiment(overrides: Partial<Experiment> = {}): Experiment {
  return {
    id: 'exp-1',
    name: 'Higher topK',
    description: 'Does a higher topK help?',
    status: 'draft',
    baselineConfig: {},
    variantConfig: { topK: 10 },
    trafficSplit: 0.3,
    collection: 'docs',
    createdAt: '2026-01-01T00:00:00Z',
    ...overrides
  }
}

// Stubs: the dialog renders its content in place (Vuetify teleports it otherwise); the textarea
// is a plain one because VTextarea's auto-grow makes happy-dom overflow its stack resolving CSS
const VDialogStub = {
  props: ['modelValue'],
  template: '<div v-if="modelValue"><slot /></div>'
}
const VTextareaStub = {
  props: ['modelValue'],
  emits: ['update:modelValue'],
  template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />'
}

async function mountView(experiments: Experiment[]) {
  api.listExperiments.mockResolvedValue({ experiments, total: experiments.length })
  api.getRunningExperiment.mockResolvedValue(null)
  const wrapper = mount(Experiments, { global: { stubs: { VDialog: VDialogStub, VTextarea: VTextareaStub } }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

describe('Experiments view: editing a draft', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.resetAllMocks()
    document.body.innerHTML = ''
  })

  it('offers Edit on drafts only', async () => {
    const wrapper = await mountView([
      experiment(),
      experiment({ id: 'exp-2', name: 'Running one', status: 'running' }),
      experiment({ id: 'exp-3', name: 'Done', status: 'completed' })
    ])

    expect(wrapper.findAll('[data-testid="edit-experiment"]')).toHaveLength(1)
  })

  it('opens the dialog filled with the draft, Save disabled until something changes', async () => {
    const wrapper = await mountView([experiment()])

    await wrapper.get('[data-testid="edit-experiment"]').trigger('click')

    const dialog = wrapper.get('[data-testid="experiment-dialog"]')
    expect(dialog.text()).toContain('Edit Experiment')
    expect((dialog.find('input[type="text"]').element as HTMLInputElement).value).toBe('Higher topK')
    expect((dialog.find('textarea').element as HTMLTextAreaElement).value).toBe('Does a higher topK help?')
    expect(wrapper.get('[data-testid="save-experiment"]').attributes('disabled')).toBeDefined()
  })

  it('saves only the changed field with a PATCH and closes the dialog', async () => {
    const wrapper = await mountView([experiment()])
    api.updateExperiment.mockResolvedValue({
      success: true,
      message: 'ok',
      experiment: experiment({ name: 'Renamed' })
    })

    await wrapper.get('[data-testid="edit-experiment"]').trigger('click')
    await wrapper.get('[data-testid="experiment-dialog"] input[type="text"]').setValue('Renamed')
    await wrapper.get('[data-testid="save-experiment"]').trigger('click')
    await flushPromises()

    expect(api.updateExperiment).toHaveBeenCalledWith('exp-1', { name: 'Renamed' })
    expect(wrapper.find('[data-testid="experiment-dialog"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('Renamed')
  })

  it('sends null when the description is emptied', async () => {
    const wrapper = await mountView([experiment()])
    api.updateExperiment.mockResolvedValue({ success: true, message: 'ok', experiment: experiment({ description: null }) })

    await wrapper.get('[data-testid="edit-experiment"]').trigger('click')
    await wrapper.get('[data-testid="experiment-dialog"] textarea').setValue('')
    await wrapper.get('[data-testid="save-experiment"]').trigger('click')
    await flushPromises()

    expect(api.updateExperiment).toHaveBeenCalledWith('exp-1', { description: null })
  })

  it('keeps the dialog open and shows the server\'s error (409)', async () => {
    const wrapper = await mountView([experiment()])
    const conflict: AppError = {
      code: 'CONFLICT',
      message: "Cannot update experiment 'Higher topK': it is running",
      statusCode: 409,
      retryable: false,
      details: { success: false, experiment: experiment({ status: 'running' }) }
    }
    api.updateExperiment.mockRejectedValue(conflict)

    await wrapper.get('[data-testid="edit-experiment"]').trigger('click')
    await wrapper.get('[data-testid="experiment-dialog"] input[type="text"]').setValue('Renamed')
    await wrapper.get('[data-testid="save-experiment"]').trigger('click')
    await flushPromises()

    const alert = wrapper.get('[data-testid="experiment-form-error"]')
    expect(alert.text()).toContain('it is running')
    expect(wrapper.find('[data-testid="experiment-dialog"]').exists()).toBe(true)
    // the card now shows the experiment's real status
    expect(wrapper.findAll('[data-testid="edit-experiment"]')).toHaveLength(0)
  })

  it('does not leave the dialog\'s error in the page alert after Cancel', async () => {
    const wrapper = await mountView([experiment()])
    api.updateExperiment.mockRejectedValue({
      code: 'VALIDATION_ERROR',
      message: 'trafficSplit must be between 0 and 1',
      statusCode: 400,
      retryable: false
    } satisfies AppError)

    await wrapper.get('[data-testid="edit-experiment"]').trigger('click')
    await wrapper.get('[data-testid="experiment-dialog"] input[type="text"]').setValue('Renamed')
    await wrapper.get('[data-testid="save-experiment"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="experiment-form-error"]').text()).toContain('trafficSplit')

    // Cancel is the only button of the dialog without a data-testid
    await wrapper.get('[data-testid="experiment-dialog"] button.v-btn:not([data-testid])').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="experiment-dialog"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('trafficSplit must be between 0 and 1')
  })

  it('creates with the same dialog: no error carried over, plain create request', async () => {
    const wrapper = await mountView([experiment()])
    api.createExperiment.mockResolvedValue({ experiment: experiment({ id: 'exp-9', name: 'Fresh' }), message: 'ok' } as never)

    await wrapper.get('[data-testid="edit-experiment"]').trigger('click')
    await wrapper.get('[data-testid="experiment-dialog"] button.v-btn:not([data-testid])').trigger('click') // Cancel
    await wrapper.findAll('button').find((b) => b.text() === 'New Experiment')!.trigger('click')

    const dialog = wrapper.get('[data-testid="experiment-dialog"]')
    expect(dialog.text()).toContain('Create New Experiment')
    await dialog.get('input[type="text"]').setValue('Fresh')
    await wrapper.get('[data-testid="save-experiment"]').trigger('click')
    await flushPromises()

    expect(api.createExperiment).toHaveBeenCalledWith({ name: 'Fresh', variantConfig: {}, trafficSplit: 0.5 })
    expect(api.updateExperiment).not.toHaveBeenCalled()
  })
})
