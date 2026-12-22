import type {
  CreateExperimentRequest,
  Experiment,
  ExperimentConfigSnapshot,
  UpdateExperimentRequest
} from '@/types/api'

/** The fields of the experiment dialog, shared by "New Experiment" and "Edit". */
export interface ExperimentForm {
  name: string
  description: string | null
  collection: string | null
  trafficSplit: number
  variantConfig: ExperimentConfigSnapshot
}

export function emptyExperimentForm(): ExperimentForm {
  return { name: '', description: '', collection: '', trafficSplit: 0.5, variantConfig: {} }
}

/** The form for editing `experiment`; its variant config is copied, so cancelling changes nothing. */
export function experimentToForm(experiment: Experiment): ExperimentForm {
  return {
    name: experiment.name,
    description: experiment.description ?? '',
    collection: experiment.collection ?? '',
    trafficSplit: experiment.trafficSplit,
    variantConfig: cleanConfig(experiment.variantConfig)
  }
}

/**
 * A config without its blank settings. A number field that was typed in and then emptied holds
 * `''`, a cleared select holds `null`: neither is a setting, so the key is dropped. (`0` is one.)
 */
export function cleanConfig(config: ExperimentConfigSnapshot | undefined): ExperimentConfigSnapshot {
  const cleaned: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(config ?? {})) {
    if (value !== undefined && value !== null && value !== '') cleaned[key] = value
  }
  return cleaned as ExperimentConfigSnapshot
}

/** The body of `POST /experiments` for the form; blank optional fields are left out. */
export function buildCreateRequest(form: ExperimentForm): CreateExperimentRequest {
  const request: CreateExperimentRequest = {
    name: form.name,
    variantConfig: cleanConfig(form.variantConfig),
    trafficSplit: form.trafficSplit
  }
  if (form.description) request.description = form.description
  if (form.collection) request.collection = form.collection
  return request
}

function sameConfig(a: ExperimentConfigSnapshot, b: ExperimentConfigSnapshot): boolean {
  const left = a as Record<string, unknown>
  const right = b as Record<string, unknown>
  const keys = Object.keys(left)
  return keys.length === Object.keys(right).length && keys.every((key) => left[key] === right[key])
}

/**
 * The body of `PATCH /experiments/{id}`: only what the form changed. Fields left out stay as
 * they are; emptying the description or the collection sends `null`, which clears it. The
 * variant config is replaced as a whole, so it is sent complete, with cleared settings gone.
 */
export function buildExperimentPatch(original: Experiment, form: ExperimentForm): UpdateExperimentRequest {
  const patch: UpdateExperimentRequest = {}

  const name = form.name.trim()
  if (name !== original.name) patch.name = name

  const description = form.description || null
  if (description !== (original.description ?? null)) patch.description = description

  const collection = form.collection || null
  if (collection !== (original.collection ?? null)) patch.collection = collection

  if (Math.abs(form.trafficSplit - original.trafficSplit) > 1e-9) patch.trafficSplit = form.trafficSplit

  const variantConfig = cleanConfig(form.variantConfig)
  if (!sameConfig(variantConfig, cleanConfig(original.variantConfig))) patch.variantConfig = variantConfig

  return patch
}
