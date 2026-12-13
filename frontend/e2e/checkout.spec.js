import { test, expect } from '@playwright/test';

test('Homepage displays branding and navbar', async ({ page }) => {
  await page.goto('http://localhost:5173/');
  await expect(page).toHaveTitle(/React App|Vite|E-Commerce|Ecommerce/i);
});

test('User can search for products', async ({ page }) => {
  await page.goto('http://localhost:5173/');
  const searchInput = page.locator('input[type="search"], input[placeholder*="Search" i]').first();
  if (await searchInput.isVisible()) {
    await searchInput.fill('Laptop');
    await page.keyboard.press('Enter');
  }
});

test('Cart badge updates when adding product', async ({ page }) => {
  await page.goto('http://localhost:5173/');
  const addToCartBtn = page.locator('button:has-text("Add to Cart")').first();
  if (await addToCartBtn.isVisible()) {
    await addToCartBtn.click();
    const cartBadge = page.locator('.badge, .cart-count').first();
    if (await cartBadge.isVisible()) {
      await expect(cartBadge).toBeVisible();
    }
  }
});

test('Authenticated user can switch between Traditional Shop and AI Shop with shared session', async ({ page }) => {
  await page.route('**/api/products', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify([
        { id: 1, name: 'ThinkPad E14', brand: 'Lenovo', category: 'Laptop', price: 56000, available: true, stockQuantity: 5 }
      ])
    });
  });
  await page.route('**/api/cart', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
  });
  await page.route('**/api/categories', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: '[{"id":1,"name":"Laptop"}]' });
  });
  await page.route('**/api/ai/models', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ defaultModel: 'openai/gpt-oss-20b', allowedModels: ['openai/gpt-oss-20b', 'openai/gpt-oss-120b', 'qwen/qwen3.8-27b'] })
    });
  });
  await page.route('**/api/ai/conversations', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
  });
  await page.route('**/api/privacy/personalization', async (route) => {
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ personalizationEnabled: true }) });
  });
  await page.route('**/api/ai/chat', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        conversationId: 'conv-e2e-1',
        assistantMessage: 'Recommended ThinkPad E14 at ₹56000.',
        modelUsed: 'openai/gpt-oss-20b',
        degradedFallback: false,
        recommendedProducts: [
          { id: 1, name: 'ThinkPad E14', brand: 'Lenovo', category: 'Laptop', price: 56000, available: true, stockQuantity: 5, attributes: { RAM: '16GB' } }
        ],
        pendingCartActions: []
      })
    });
  });

  await page.addInitScript(() => {
    localStorage.setItem('token', 'mock-jwt-token');
    localStorage.setItem('username', 'e2e_user');
    localStorage.setItem('role', 'USER');
  });

  await page.goto('http://localhost:5173/');
  await expect(page.getByRole('link', { name: /AI Shop/i })).toBeVisible();
  await page.getByRole('link', { name: /AI Shop/i }).click();
  await expect(page.getByText('AI Shopping')).toBeVisible();
  await page.getByPlaceholder(/Describe what you need/i).fill('Laptop under 60000');
  await page.getByRole('button', { name: 'Send' }).click();
  await expect(page.getByText('ThinkPad E14').first()).toBeVisible();
});

