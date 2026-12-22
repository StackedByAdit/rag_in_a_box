import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import type { AppError } from '@/composables/useApiError'

vi.mock('@/api/users', () => ({
  getUsers: vi.fn(),
  createUser: vi.fn(),
  deleteUser: vi.fn(),
  resetPassword: vi.fn()
}))

import * as usersApi from '@/api/users'
import Users from '../Users.vue'

const api = vi.mocked(usersApi)

// Renders the dialog's content in place (Vuetify teleports it otherwise)
const VDialogStub = {
  props: ['modelValue'],
  template: '<div v-if="modelValue" class="dialog"><slot /></div>'
}

async function mountView() {
  api.getUsers.mockResolvedValue({
    users: [
      { id: 1, username: 'admin', role: 'admin' },
      { id: 2, username: 'second', role: 'admin' }
    ],
    total: 2
  })
  const wrapper = mount(Users, { global: { stubs: { VDialog: VDialogStub } } })
  await flushPromises()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountView>>

/** The icon button with `icon` in the row of the user at `index`. */
function rowButton(wrapper: Wrapper, index: number, icon: string) {
  return wrapper.findAll('tbody tr')[index].findAll('button').find((b) => b.find(`.${icon}`).exists())!
}

function dialogButton(wrapper: Wrapper, text: string) {
  return wrapper.findAll('.dialog button').find((b) => b.text() === text)!
}

describe('Users view', () => {
  beforeEach(() => {
    vi.resetAllMocks()
  })

  it('shows why a user could not be deleted, without the dialog in front', async () => {
    const wrapper = await mountView()
    const conflict: AppError = {
      code: 'CONFLICT',
      message: 'The last administrator cannot be deleted',
      statusCode: 409,
      retryable: false
    }
    api.deleteUser.mockRejectedValue(conflict)

    await rowButton(wrapper, 0, 'mdi-delete').trigger('click')
    await dialogButton(wrapper, 'Delete').trigger('click')
    await flushPromises()

    expect(api.deleteUser).toHaveBeenCalledWith(1)
    expect(wrapper.find('.dialog').exists()).toBe(false)
    expect(wrapper.text()).toContain('The last administrator cannot be deleted')
  })

  it('makes a request after a password reset, so resetting your own leads to the login page', async () => {
    const wrapper = await mountView()
    api.resetPassword.mockResolvedValue()

    await rowButton(wrapper, 0, 'mdi-key').trigger('click')
    await wrapper.get('.dialog input').setValue('a-new-long-password')
    await dialogButton(wrapper, 'Reset').trigger('click')
    await flushPromises()

    expect(api.resetPassword).toHaveBeenCalledWith(1, 'a-new-long-password')
    expect(wrapper.find('.dialog').exists()).toBe(false)
    expect(api.getUsers).toHaveBeenCalledTimes(2)
  })
})
