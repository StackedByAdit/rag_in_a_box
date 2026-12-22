<script setup lang="ts">
import { onMounted, computed, ref, watch } from 'vue'
import { useExperimentsStore } from '@/stores/experiments'
import type { ExperimentStatus, ExperimentConfigSnapshot, Experiment } from '@/types/api'
import {
  buildCreateRequest,
  buildExperimentPatch,
  emptyExperimentForm,
  experimentToForm,
  type ExperimentForm
} from '@/composables/experimentForm'

const experimentsStore = useExperimentsStore()

const experiments = computed(() => experimentsStore.filteredExperiments)
const loading = computed(() => experimentsStore.loading)
const error = computed(() => experimentsStore.error)
const runningExperiment = computed(() => experimentsStore.runningExperiment)

// Counts
const totalCount = computed(() => experimentsStore.totalCount)
const draftCount = computed(() => experimentsStore.draftCount)
const runningCount = computed(() => experimentsStore.runningCount)
const completedCount = computed(() => experimentsStore.completedCount)

// Filter
const statusFilter = computed({
  get: () => experimentsStore.statusFilter,
  set: (value) => experimentsStore.setStatusFilter(value)
})

// Create / edit dialog: one form for both. `editingExperiment` is set when editing a draft.
const formDialog = ref(false)
const editingExperiment = ref<Experiment | null>(null)
const isEditing = computed(() => editingExperiment.value !== null)
const form = ref<ExperimentForm>(emptyExperimentForm())

// A dialog error belongs to the dialog: closing it (Cancel, Esc, click outside) must not leave
// the message to show up in the page's alert
watch(formDialog, (open) => {
  if (!open) experimentsStore.clearError()
})

// What Save sends when editing: only the changed fields
const patch = computed(() =>
  editingExperiment.value ? buildExperimentPatch(editingExperiment.value, form.value) : null
)
const canSave = computed(() => {
  if (!form.value.name.trim()) return false
  return !isEditing.value || Object.keys(patch.value ?? {}).length > 0
})

// Results dialog
const resultsDialog = ref(false)
const selectedExperiment = ref<Experiment | null>(null)
const currentResults = computed(() => experimentsStore.currentResults)

const statusColors: Record<ExperimentStatus, string> = {
  draft: 'grey',
  running: 'success',
  completed: 'primary',
  archived: 'warning'
}

const statusIcons: Record<ExperimentStatus, string> = {
  draft: 'mdi-pencil',
  running: 'mdi-play-circle',
  completed: 'mdi-check-circle',
  archived: 'mdi-archive'
}

function formatDate(dateStr?: string | null): string {
  if (!dateStr) return '-'
  return new Date(dateStr).toLocaleDateString('en-US', {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit'
  })
}

function formatTrafficSplit(split: number): string {
  return `${Math.round((1 - split) * 100)}% / ${Math.round(split * 100)}%`
}

function formatConfigSnapshot(config: ExperimentConfigSnapshot): string {
  const parts: string[] = []
  if (config.topK != null) parts.push(`topK: ${config.topK}`)
  if (config.fusionStrategy) parts.push(`fusion: ${config.fusionStrategy}`)
  if (config.rrfK != null) parts.push(`rrfK: ${config.rrfK}`)
  if (config.reranking) parts.push(`reranking: ${config.reranking}`)
  if (config.systemPrompt) parts.push(`prompt: "${config.systemPrompt.slice(0, 40)}${config.systemPrompt.length > 40 ? '...' : ''}"`)
  if (config.llmTemperature != null) parts.push(`temp: ${config.llmTemperature}`)
  return parts.length > 0 ? parts.join(', ') : 'Default'
}

async function loadData() {
  await Promise.all([
    experimentsStore.fetchExperiments(),
    experimentsStore.fetchRunningExperiment()
  ])
}

function openCreateDialog() {
  editingExperiment.value = null
  form.value = emptyExperimentForm()
  experimentsStore.clearError()
  formDialog.value = true
}

function openEditDialog(experiment: Experiment) {
  editingExperiment.value = experiment
  form.value = experimentToForm(experiment)
  experimentsStore.clearError()
  formDialog.value = true
}

async function saveExperiment() {
  const editing = editingExperiment.value
  const saved = editing
    ? await experimentsStore.updateExperiment(editing.id, patch.value ?? {})
    : await experimentsStore.createExperiment(buildCreateRequest(form.value))
  if (saved) {
    formDialog.value = false
  }
}

async function startExperiment(id: string) {
  await experimentsStore.startExperiment(id)
}

async function stopExperiment(id: string) {
  await experimentsStore.stopExperiment(id)
}

async function archiveExperiment(id: string) {
  await experimentsStore.archiveExperiment(id)
}

async function deleteExperiment(id: string) {
  if (confirm('Are you sure you want to delete this experiment?')) {
    await experimentsStore.deleteExperiment(id)
  }
}

async function viewResults(experiment: Experiment) {
  selectedExperiment.value = experiment
  await experimentsStore.fetchResults(experiment.id)
  resultsDialog.value = true
}

function getChangeColor(change: string): string {
  if (change.startsWith('+')) return 'success'
  if (change.startsWith('-')) return 'error'
  return 'grey'
}

const metricLabels: Record<string, string> = {
  latencyMs: 'Latency (ms)',
  rating: 'Rating',
  errorRate: 'Error rate',
  positiveRate: 'Positive ratings (4-5)',
}

const testLabels: Record<string, string> = {
  'welch-t': "Welch's t-test",
  'two-proportion-z': 'Two-proportion z-test',
}

function formatMetricValue(metric: string, value: number): string {
  if (metric === 'errorRate' || metric === 'positiveRate') return `${(value * 100).toFixed(1)}%`
  if (metric === 'latencyMs') return value.toFixed(0)
  return value.toFixed(2)
}

function formatPValue(p: number): string {
  return p < 0.001 ? '< 0.001' : p.toFixed(3)
}

function formatRate(rate?: number): string {
  return rate === undefined ? '-' : `${(rate * 100).toFixed(1)}%`
}

onMounted(() => {
  loadData()
})
</script>

<template>
  <div>
    <div class="d-flex align-center mb-6">
      <h1 class="text-h4">A/B Experiments</h1>
      <v-spacer></v-spacer>
      <v-btn color="primary" prepend-icon="mdi-plus" @click="openCreateDialog">
        New Experiment
      </v-btn>
      <v-btn class="ml-2" icon="mdi-refresh" variant="text" @click="loadData" :loading="loading" />
    </div>

    <!-- Error Alert -->
    <v-alert v-if="error && !formDialog" type="error" class="mb-4" closable @click:close="experimentsStore.clearError()">
      {{ error }}
    </v-alert>

    <!-- Running Experiment Banner -->
    <v-alert v-if="runningExperiment" type="success" variant="tonal" class="mb-4">
      <div class="d-flex align-center">
        <v-icon start>mdi-play-circle</v-icon>
        <div>
          <strong>Running:</strong> {{ runningExperiment.name }}
          <span class="text-grey ml-2">({{ formatTrafficSplit(runningExperiment.trafficSplit) }} baseline/variant)</span>
        </div>
        <v-spacer />
        <v-btn color="error" size="small" variant="text" @click="stopExperiment(runningExperiment.id)">
          Stop Experiment
        </v-btn>
        <v-btn color="primary" size="small" variant="text" class="ml-2" @click="viewResults(runningExperiment)">
          View Results
        </v-btn>
      </div>
    </v-alert>

    <!-- Summary Cards -->
    <v-row v-if="loading && experiments.length === 0">
      <v-col v-for="i in 4" :key="i" cols="12" sm="6" md="3">
        <v-skeleton-loader type="card" height="100"></v-skeleton-loader>
      </v-col>
    </v-row>

    <v-row v-else>
      <v-col cols="12" sm="6" md="3">
        <v-card
          class="pa-4 cursor-pointer"
          :variant="statusFilter === null ? 'elevated' : 'outlined'"
          @click="statusFilter = null"
        >
          <div class="d-flex align-center">
            <v-icon size="36" class="mr-3" color="primary">mdi-flask</v-icon>
            <div>
              <div class="text-h5">{{ totalCount }}</div>
              <div class="text-subtitle-2 text-grey">Total</div>
            </div>
          </div>
        </v-card>
      </v-col>

      <v-col cols="12" sm="6" md="3">
        <v-card
          class="pa-4 cursor-pointer"
          :variant="statusFilter === 'draft' ? 'elevated' : 'outlined'"
          @click="statusFilter = statusFilter === 'draft' ? null : 'draft'"
        >
          <div class="d-flex align-center">
            <v-icon size="36" class="mr-3" color="grey">mdi-pencil</v-icon>
            <div>
              <div class="text-h5">{{ draftCount }}</div>
              <div class="text-subtitle-2 text-grey">Draft</div>
            </div>
          </div>
        </v-card>
      </v-col>

      <v-col cols="12" sm="6" md="3">
        <v-card
          class="pa-4 cursor-pointer"
          :color="runningCount > 0 ? 'success' : undefined"
          :variant="statusFilter === 'running' ? 'elevated' : (runningCount > 0 ? 'tonal' : 'outlined')"
          @click="statusFilter = statusFilter === 'running' ? null : 'running'"
        >
          <div class="d-flex align-center">
            <v-icon size="36" class="mr-3" :color="runningCount > 0 ? 'success' : 'grey'">mdi-play-circle</v-icon>
            <div>
              <div class="text-h5">{{ runningCount }}</div>
              <div class="text-subtitle-2 text-grey">Running</div>
            </div>
          </div>
        </v-card>
      </v-col>

      <v-col cols="12" sm="6" md="3">
        <v-card
          class="pa-4 cursor-pointer"
          :variant="statusFilter === 'completed' ? 'elevated' : 'outlined'"
          @click="statusFilter = statusFilter === 'completed' ? null : 'completed'"
        >
          <div class="d-flex align-center">
            <v-icon size="36" class="mr-3" color="primary">mdi-check-circle</v-icon>
            <div>
              <div class="text-h5">{{ completedCount }}</div>
              <div class="text-subtitle-2 text-grey">Completed</div>
            </div>
          </div>
        </v-card>
      </v-col>
    </v-row>

    <!-- Experiments List -->
    <v-progress-linear v-if="loading" indeterminate color="primary" class="my-4" />

    <div v-if="experiments.length === 0 && !loading" class="text-center py-12">
      <v-icon size="64" color="grey" class="mb-4">mdi-flask-empty-outline</v-icon>
      <h3 class="text-h5 mb-2">No Experiments Yet</h3>
      <p class="text-body-1 text-grey mb-4">
        Create your first A/B test experiment to compare different RAG configurations.
      </p>
      <v-btn color="primary" @click="openCreateDialog">Create Experiment</v-btn>
    </div>

    <v-card v-for="experiment in experiments" :key="experiment.id" class="mb-3">
      <v-card-item>
        <template #prepend>
          <v-icon :color="statusColors[experiment.status]" size="large">
            {{ statusIcons[experiment.status] }}
          </v-icon>
        </template>

        <v-card-title>
          {{ experiment.name }}
          <v-chip size="x-small" :color="statusColors[experiment.status]" class="ml-2">
            {{ experiment.status }}
          </v-chip>
        </v-card-title>

        <v-card-subtitle>
          Created {{ formatDate(experiment.createdAt) }}
          <span v-if="experiment.startedAt"> | Started {{ formatDate(experiment.startedAt) }}</span>
          <span v-if="experiment.endedAt"> | Ended {{ formatDate(experiment.endedAt) }}</span>
        </v-card-subtitle>

        <template #append>
          <v-btn
            v-if="experiment.status === 'draft'"
            color="primary"
            size="small"
            variant="text"
            class="mr-2"
            prepend-icon="mdi-pencil-outline"
            data-testid="edit-experiment"
            @click="openEditDialog(experiment)"
          >
            Edit
          </v-btn>
          <v-btn
            v-if="experiment.status === 'draft'"
            color="success"
            size="small"
            variant="tonal"
            class="mr-2"
            @click="startExperiment(experiment.id)"
          >
            Start
          </v-btn>
          <v-btn
            v-if="experiment.status === 'running'"
            color="error"
            size="small"
            variant="tonal"
            class="mr-2"
            @click="stopExperiment(experiment.id)"
          >
            Stop
          </v-btn>
          <v-btn
            v-if="experiment.status === 'completed' || experiment.status === 'running'"
            color="primary"
            size="small"
            variant="text"
            class="mr-2"
            @click="viewResults(experiment)"
          >
            Results
          </v-btn>
          <v-menu>
            <template v-slot:activator="{ props }">
              <v-btn icon="mdi-dots-vertical" variant="text" v-bind="props" />
            </template>
            <v-list density="compact">
              <v-list-item
                v-if="experiment.status === 'completed' || experiment.status === 'draft'"
                @click="archiveExperiment(experiment.id)"
              >
                <v-list-item-title>Archive</v-list-item-title>
              </v-list-item>
              <v-list-item
                v-if="experiment.status === 'draft'"
                @click="deleteExperiment(experiment.id)"
              >
                <v-list-item-title class="text-error">Delete</v-list-item-title>
              </v-list-item>
            </v-list>
          </v-menu>
        </template>
      </v-card-item>

      <v-card-text v-if="experiment.description">
        <p class="text-body-2">{{ experiment.description }}</p>
      </v-card-text>

      <v-divider />

      <v-card-text>
        <v-row>
          <v-col cols="12" md="4">
            <div class="text-subtitle-2 text-grey mb-1">Traffic Split</div>
            <div>{{ formatTrafficSplit(experiment.trafficSplit) }}</div>
            <div class="text-caption text-grey">Baseline / Variant</div>
          </v-col>
          <v-col cols="12" md="4">
            <div class="text-subtitle-2 text-grey mb-1">Baseline Config</div>
            <div class="text-body-2">{{ formatConfigSnapshot(experiment.baselineConfig) }}</div>
          </v-col>
          <v-col cols="12" md="4">
            <div class="text-subtitle-2 text-grey mb-1">Variant Config</div>
            <div class="text-body-2 text-primary">{{ formatConfigSnapshot(experiment.variantConfig) }}</div>
          </v-col>
        </v-row>
      </v-card-text>
    </v-card>

    <!-- Create / Edit Experiment Dialog -->
    <v-dialog v-model="formDialog" max-width="700">
      <v-card data-testid="experiment-dialog">
        <v-card-title>{{ isEditing ? 'Edit Experiment' : 'Create New Experiment' }}</v-card-title>
        <v-card-text>
          <v-alert v-if="error" type="error" class="mb-4" data-testid="experiment-form-error">
            {{ error }}
          </v-alert>

          <v-text-field
            v-model="form.name"
            label="Experiment Name"
            placeholder="e.g., Test higher topK"
            required
            class="mb-4"
          />

          <v-textarea
            v-model="form.description"
            label="Description (optional)"
            placeholder="Describe what you're testing and why"
            rows="2"
            class="mb-4"
          />

          <v-text-field
            v-model="form.collection"
            label="Collection Filter (optional)"
            placeholder="Leave empty to apply to all collections"
            class="mb-4"
          />

          <v-slider
            v-model="form.trafficSplit"
            label="Traffic Split (% to Variant)"
            :min="0.1"
            :max="0.9"
            :step="0.1"
            thumb-label
            class="mb-4"
          >
            <template v-slot:append>
              <span class="text-body-2">{{ Math.round((form.trafficSplit || 0.5) * 100) }}%</span>
            </template>
          </v-slider>

          <v-divider class="mb-4" />

          <h4 class="text-subtitle-1 mb-2">Variant Configuration</h4>
          <p class="text-caption text-grey mb-3">Configure the parameters you want to test. Leave blank to use defaults.</p>

          <v-row>
            <v-col cols="12" md="3">
              <v-text-field
                v-model.number="form.variantConfig.topK"
                label="Top K"
                type="number"
                placeholder="5"
                density="compact"
              />
            </v-col>
            <v-col cols="12" md="3">
              <v-text-field
                v-model.number="form.variantConfig.llmTemperature"
                label="LLM Temperature"
                type="number"
                min="0"
                max="2"
                step="0.1"
                placeholder="0.1"
                density="compact"
                data-testid="variant-temperature"
              />
            </v-col>
            <v-col cols="12" md="3">
              <v-select
                v-model="form.variantConfig.fusionStrategy"
                label="Fusion Strategy"
                :items="['rrf', 'weighted', 'vector_only', 'keyword_only']"
                density="compact"
                clearable
              />
            </v-col>
            <v-col cols="12" md="3">
              <v-select
                v-model="form.variantConfig.reranking"
                label="Reranking"
                :items="['none', 'cohere', 'llm']"
                density="compact"
                clearable
              />
            </v-col>
            <v-col cols="12">
              <v-textarea
                v-model="form.variantConfig.systemPrompt"
                label="System Prompt"
                rows="2"
                auto-grow
                density="compact"
                clearable
              />
            </v-col>
          </v-row>
          <p class="text-caption text-grey">
            Each group runs with its own settings: every one given is applied to the group's queries.
          </p>
        </v-card-text>

        <v-card-actions>
          <v-spacer />
          <v-btn variant="text" @click="formDialog = false">Cancel</v-btn>
          <v-btn
            color="primary"
            variant="elevated"
            @click="saveExperiment"
            :disabled="!canSave"
            data-testid="save-experiment"
          >
            {{ isEditing ? 'Save Changes' : 'Create Experiment' }}
          </v-btn>
        </v-card-actions>
      </v-card>
    </v-dialog>

    <!-- Results Dialog -->
    <v-dialog v-model="resultsDialog" max-width="900">
      <v-card v-if="currentResults">
        <v-card-title class="d-flex align-center">
          <span>Experiment Results: {{ currentResults.experimentName }}</span>
          <v-chip size="small" :color="statusColors[currentResults.status]" class="ml-2">
            {{ currentResults.status }}
          </v-chip>
        </v-card-title>

        <v-card-subtitle v-if="currentResults.duration">
          Duration: {{ currentResults.duration }}
        </v-card-subtitle>

        <v-card-text>
          <!-- Metrics Comparison -->
          <v-row>
            <v-col cols="12" md="6">
              <v-card variant="outlined">
                <v-card-title class="text-subtitle-1">
                  <v-icon start color="grey">mdi-target</v-icon>
                  Baseline
                </v-card-title>
                <v-card-text>
                  <v-table density="compact">
                    <tbody>
                      <tr>
                        <td>Queries</td>
                        <td class="text-right">{{ currentResults.baseline.queryCount }}</td>
                      </tr>
                      <tr>
                        <td>Error Rate</td>
                        <td class="text-right">{{ formatRate(currentResults.baseline.errorRate) }}</td>
                      </tr>
                      <tr>
                        <td>Avg Latency</td>
                        <td class="text-right">{{ currentResults.baseline.avgLatencyMs.toFixed(0) }}ms</td>
                      </tr>
                      <tr>
                        <td>Avg Rating</td>
                        <td class="text-right">{{ currentResults.baseline.avgRating?.toFixed(2) || '-' }}</td>
                      </tr>
                      <tr>
                        <td>Rated Queries</td>
                        <td class="text-right">{{ currentResults.baseline.ratedCount }}</td>
                      </tr>
                      <tr>
                        <td>Avg Chunks Used</td>
                        <td class="text-right">{{ currentResults.baseline.avgChunksUsed.toFixed(1) }}</td>
                      </tr>
                    </tbody>
                  </v-table>
                </v-card-text>
              </v-card>
            </v-col>

            <v-col cols="12" md="6">
              <v-card variant="outlined" color="primary">
                <v-card-title class="text-subtitle-1">
                  <v-icon start color="primary">mdi-flask</v-icon>
                  Variant
                </v-card-title>
                <v-card-text>
                  <v-table density="compact">
                    <tbody>
                      <tr>
                        <td>Queries</td>
                        <td class="text-right">{{ currentResults.variant.queryCount }}</td>
                      </tr>
                      <tr>
                        <td>Error Rate</td>
                        <td class="text-right">{{ formatRate(currentResults.variant.errorRate) }}</td>
                      </tr>
                      <tr>
                        <td>Avg Latency</td>
                        <td class="text-right">{{ currentResults.variant.avgLatencyMs.toFixed(0) }}ms</td>
                      </tr>
                      <tr>
                        <td>Avg Rating</td>
                        <td class="text-right">{{ currentResults.variant.avgRating?.toFixed(2) || '-' }}</td>
                      </tr>
                      <tr>
                        <td>Rated Queries</td>
                        <td class="text-right">{{ currentResults.variant.ratedCount }}</td>
                      </tr>
                      <tr>
                        <td>Avg Chunks Used</td>
                        <td class="text-right">{{ currentResults.variant.avgChunksUsed.toFixed(1) }}</td>
                      </tr>
                    </tbody>
                  </v-table>
                </v-card-text>
              </v-card>
            </v-col>
          </v-row>

          <!-- Analysis -->
          <v-card variant="tonal" class="mt-4">
            <v-card-title class="text-subtitle-1">
              <v-icon start>mdi-chart-bar</v-icon>
              Analysis
            </v-card-title>
            <v-card-text>
              <v-row>
                <v-col cols="12" sm="3">
                  <div class="text-center">
                    <div class="text-h5" :class="`text-${getChangeColor(currentResults.analysis.latencyChange)}`">
                      {{ currentResults.analysis.latencyChange }}
                    </div>
                    <div class="text-caption">Latency Change</div>
                  </div>
                </v-col>
                <v-col cols="12" sm="3">
                  <div class="text-center">
                    <div class="text-h5" :class="currentResults.analysis.ratingChange ? `text-${getChangeColor(currentResults.analysis.ratingChange)}` : 'text-grey'">
                      {{ currentResults.analysis.ratingChange || '-' }}
                    </div>
                    <div class="text-caption">Rating Change</div>
                  </div>
                </v-col>
                <v-col cols="12" sm="3">
                  <div class="text-center">
                    <div class="text-h5" :class="`text-${getChangeColor(currentResults.analysis.chunksUsedChange)}`">
                      {{ currentResults.analysis.chunksUsedChange }}
                    </div>
                    <div class="text-caption">Chunks Used Change</div>
                  </div>
                </v-col>
                <v-col cols="12" sm="3">
                  <div class="text-center">
                    <div class="text-h5 text-grey">
                      {{ currentResults.analysis.errorRateChange || '-' }}
                    </div>
                    <div class="text-caption">Error Rate Change</div>
                  </div>
                </v-col>
              </v-row>

              <!-- Two-sample tests, variant against baseline -->
              <v-table v-if="currentResults.analysis.tests?.length" density="compact" class="mt-4">
                <thead>
                  <tr>
                    <th>Metric</th>
                    <th>Test</th>
                    <th class="text-right">Baseline</th>
                    <th class="text-right">Variant</th>
                    <th class="text-right">p-value</th>
                    <th class="text-right">Significant (p &lt; 0.05)</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="test in currentResults.analysis.tests" :key="test.metric">
                    <td>{{ metricLabels[test.metric] || test.metric }}</td>
                    <td>{{ testLabels[test.test] || test.test }}</td>
                    <td class="text-right">{{ formatMetricValue(test.metric, test.baseline) }}</td>
                    <td class="text-right">{{ formatMetricValue(test.metric, test.variant) }}</td>
                    <td class="text-right">{{ formatPValue(test.pValue) }}</td>
                    <td class="text-right">
                      <v-chip :color="test.significant ? 'success' : 'grey'" size="small" variant="tonal">
                        {{ test.significant ? 'Yes' : 'No' }}
                      </v-chip>
                    </td>
                  </tr>
                </tbody>
              </v-table>
              <div v-else class="text-caption text-center mt-4">
                Not enough data for a significance test yet.
              </div>
            </v-card-text>
          </v-card>
        </v-card-text>

        <v-card-actions>
          <v-spacer />
          <v-btn variant="text" @click="resultsDialog = false">Close</v-btn>
        </v-card-actions>
      </v-card>

      <v-card v-else>
        <v-card-text class="text-center py-8">
          <v-progress-circular indeterminate color="primary" />
          <div class="mt-4">Loading results...</div>
        </v-card-text>
      </v-card>
    </v-dialog>
  </div>
</template>

<style scoped>
.cursor-pointer {
  cursor: pointer;
}
</style>
