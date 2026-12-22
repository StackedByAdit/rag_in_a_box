import { test, expect } from '@playwright/test'
import { uniqueName } from './support/api'

test.describe('Experiments', () => {
  test('edits a draft experiment from its card', async ({ page, request }) => {
    const name = uniqueName('edit-draft')
    const created = await request.post('/api/v1/experiments', {
      data: { name, description: 'a desciption with a typo', variantConfig: { topK: 3 }, trafficSplit: 0.3 }
    })
    expect(created.ok(), `create experiment: ${created.status()} ${await created.text()}`).toBeTruthy()
    const { experiment } = (await created.json()) as { experiment: { id: string } }

    await page.goto('experiments')
    const card = page.locator('.v-card').filter({ hasText: name })
    await expect(card).toHaveCount(1)
    await card.getByTestId('edit-experiment').click()

    // The dialog opens with the draft's values
    const dialog = page.getByTestId('experiment-dialog')
    await expect(dialog.getByText('Edit Experiment')).toBeVisible()
    await expect(dialog.getByLabel('Experiment Name')).toHaveValue(name)
    await expect(dialog.getByLabel('Description (optional)')).toHaveValue('a desciption with a typo')
    await expect(dialog.getByLabel('Top K')).toHaveValue('3')
    // Nothing changed yet, so there is nothing to save
    await expect(dialog.getByTestId('save-experiment')).toBeDisabled()

    // Rename it, clear the description and change the variant's topK
    const renamed = `${name}-fixed`
    await dialog.getByLabel('Experiment Name').fill(renamed)
    await dialog.getByLabel('Description (optional)').fill('')
    await dialog.getByLabel('Top K').fill('7')
    await dialog.getByTestId('save-experiment').click()

    await expect(dialog).toBeHidden()
    const updatedCard = page.locator('.v-card').filter({ hasText: renamed })
    await expect(updatedCard).toHaveCount(1)
    await expect(updatedCard.getByText('topK: 7')).toBeVisible()
    await expect(page.getByText('a desciption with a typo')).toHaveCount(0)

    // The server has it too: the description is cleared, the traffic split and status are untouched
    const stored = await request.get(`/api/v1/experiments/${experiment.id}`)
    expect(stored.ok()).toBeTruthy()
    const body = (await stored.json()) as {
      name: string
      description?: string | null
      status: string
      trafficSplit: number
      variantConfig: { topK?: number }
    }
    expect(body.name).toBe(renamed)
    expect(body.description ?? null).toBeNull()
    expect(body.variantConfig.topK).toBe(7)
    expect(body.trafficSplit).toBeCloseTo(0.3)
    expect(body.status).toBe('draft')

    // Clean up: only drafts can be deleted, and this one still is
    await request.delete(`/api/v1/experiments/${experiment.id}`)
  })
})
