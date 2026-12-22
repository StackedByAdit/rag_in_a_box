import { defineStore } from 'pinia'
import { getErrorMessage, isAppError, isHttpStatus } from '@/composables/useApiError'
import { ref, computed } from 'vue'
import type {
  Experiment,
  ExperimentResults,
  CreateExperimentRequest,
  UpdateExperimentRequest,
  ExperimentStatus
} from '@/types/api'
import * as experimentsApi from '@/api/experiments'

export const useExperimentsStore = defineStore('experiments', () => {
  const experiments = ref<Experiment[]>([])
  const currentExperiment = ref<Experiment | null>(null)
  const runningExperiment = ref<Experiment | null>(null)
  const currentResults = ref<ExperimentResults | null>(null)
  const loading = ref(false)
  const error = ref<string | null>(null)

  // Filter state
  const statusFilter = ref<ExperimentStatus | null>(null)

  // Filtered experiments
  const filteredExperiments = computed((): Experiment[] => {
    if (!statusFilter.value) return experiments.value
    return experiments.value.filter((e) => e.status === statusFilter.value)
  })

  // Group experiments by status
  const draftExperiments = computed(() =>
    experiments.value.filter((e) => e.status === 'draft')
  )
  const runningExperiments = computed(() =>
    experiments.value.filter((e) => e.status === 'running')
  )
  const completedExperiments = computed(() =>
    experiments.value.filter((e) => e.status === 'completed')
  )
  const archivedExperiments = computed(() =>
    experiments.value.filter((e) => e.status === 'archived')
  )

  // Counts
  const totalCount = computed(() => experiments.value.length)
  const draftCount = computed(() => draftExperiments.value.length)
  const runningCount = computed(() => runningExperiments.value.length)
  const completedCount = computed(() => completedExperiments.value.length)

  async function fetchExperiments() {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.listExperiments()
      experiments.value = response.experiments
    } catch (e) {
      error.value = getErrorMessage(e)
    } finally {
      loading.value = false
    }
  }

  async function fetchRunningExperiment() {
    loading.value = true
    error.value = null
    try {
      runningExperiment.value = await experimentsApi.getRunningExperiment()
    } catch (e) {
      error.value = getErrorMessage(e)
    } finally {
      loading.value = false
    }
  }

  async function fetchExperiment(id: string) {
    loading.value = true
    error.value = null
    try {
      currentExperiment.value = await experimentsApi.getExperiment(id)
    } catch (e) {
      error.value = getErrorMessage(e)
    } finally {
      loading.value = false
    }
  }

  async function fetchResults(id: string) {
    loading.value = true
    error.value = null
    try {
      currentResults.value = await experimentsApi.getExperimentResults(id)
    } catch (e) {
      error.value = getErrorMessage(e)
    } finally {
      loading.value = false
    }
  }

  async function createExperiment(request: CreateExperimentRequest): Promise<Experiment | null> {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.createExperiment(request)
      experiments.value.unshift(response.experiment)
      return response.experiment
    } catch (e) {
      error.value = getErrorMessage(e)
      return null
    } finally {
      loading.value = false
    }
  }

  /** Replace the experiment in the list (and the open one) with its newer state. */
  function replaceExperiment(updated: Experiment) {
    const index = experiments.value.findIndex((e) => e.id === updated.id)
    if (index !== -1) {
      experiments.value[index] = updated
    }
    if (currentExperiment.value?.id === updated.id) {
      currentExperiment.value = updated
    }
  }

  /**
   * Update a draft experiment (only the fields in `request` change). Returns the updated
   * experiment, or null with `error` set to the server's message (400 invalid, 409 no longer
   * a draft, 404 gone). A 409 carries the experiment's current state, which replaces the stale
   * one in the list.
   */
  async function updateExperiment(id: string, request: UpdateExperimentRequest): Promise<Experiment | null> {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.updateExperiment(id, request)
      if (response.success && response.experiment) {
        replaceExperiment(response.experiment)
        return response.experiment
      }
      error.value = response.message
      return null
    } catch (e) {
      error.value = getErrorMessage(e)
      if (isHttpStatus(e, 409) && isAppError(e)) {
        const current = e.details?.experiment as Experiment | null | undefined
        if (current?.id === id) replaceExperiment(current)
      }
      return null
    } finally {
      loading.value = false
    }
  }

  async function startExperiment(id: string): Promise<boolean> {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.startExperiment(id)
      if (response.success && response.experiment) {
        // Update the experiment in the list
        const index = experiments.value.findIndex((e) => e.id === id)
        if (index !== -1) {
          experiments.value[index] = response.experiment
        }
        runningExperiment.value = response.experiment
      } else {
        error.value = response.message
      }
      return response.success
    } catch (e) {
      error.value = getErrorMessage(e)
      return false
    } finally {
      loading.value = false
    }
  }

  async function stopExperiment(id: string): Promise<boolean> {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.stopExperiment(id)
      if (response.success && response.experiment) {
        // Update the experiment in the list
        const index = experiments.value.findIndex((e) => e.id === id)
        if (index !== -1) {
          experiments.value[index] = response.experiment
        }
        if (runningExperiment.value?.id === id) {
          runningExperiment.value = null
        }
      } else {
        error.value = response.message
      }
      return response.success
    } catch (e) {
      error.value = getErrorMessage(e)
      return false
    } finally {
      loading.value = false
    }
  }

  async function archiveExperiment(id: string): Promise<boolean> {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.archiveExperiment(id)
      if (response.success && response.experiment) {
        // Update the experiment in the list
        const index = experiments.value.findIndex((e) => e.id === id)
        if (index !== -1) {
          experiments.value[index] = response.experiment
        }
      } else {
        error.value = response.message
      }
      return response.success
    } catch (e) {
      error.value = getErrorMessage(e)
      return false
    } finally {
      loading.value = false
    }
  }

  async function deleteExperiment(id: string): Promise<boolean> {
    loading.value = true
    error.value = null
    try {
      const response = await experimentsApi.deleteExperiment(id)
      if (response.success) {
        // Remove the experiment from the list
        experiments.value = experiments.value.filter((e) => e.id !== id)
      } else {
        error.value = response.message
      }
      return response.success
    } catch (e) {
      error.value = getErrorMessage(e)
      return false
    } finally {
      loading.value = false
    }
  }

  function setStatusFilter(status: ExperimentStatus | null) {
    statusFilter.value = status
  }

  function clearError() {
    error.value = null
  }

  return {
    // State
    experiments,
    currentExperiment,
    runningExperiment,
    currentResults,
    loading,
    error,
    statusFilter,

    // Computed
    filteredExperiments,
    draftExperiments,
    runningExperiments,
    completedExperiments,
    archivedExperiments,
    totalCount,
    draftCount,
    runningCount,
    completedCount,

    // Actions
    fetchExperiments,
    fetchRunningExperiment,
    fetchExperiment,
    fetchResults,
    createExperiment,
    updateExperiment,
    startExperiment,
    stopExperiment,
    archiveExperiment,
    deleteExperiment,
    setStatusFilter,
    clearError
  }
})
