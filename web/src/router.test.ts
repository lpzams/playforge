import { describe, expect, it } from 'vitest';
import { router } from './router';
import SetupPage from './pages/SetupPage.vue';

describe('router', () => {
  it('has the setup page at /setup', () => {
    const matched = router.resolve('/setup').matched;
    expect(matched).toHaveLength(1);
    expect(matched[0].components?.default).toBe(SetupPage);
  });
});
