import { expect, test, type Locator } from '@playwright/test';
import { boot, jump } from './compose.js';

// Safari 27.2 exposed Compose semantics even when the entire canvas was white.
// Check the pixels over the button, including both the label and its background.
async function expectPainted(button: Locator) {
  await expect(button).toBeInViewport();
  const png = await button.screenshot({ scale: 'css' });
  const hasContrast = await button.page().evaluate(async base64 => {
    const image = new Image();
    image.src = 'data:image/png;base64,' + base64;
    await image.decode();
    const context = new OffscreenCanvas(image.width, image.height).getContext('2d')!;
    context.drawImage(image, 0, 0);
    const { data } = context.getImageData(0, 0, image.width, image.height);
    const pixels = new Uint32Array(data.buffer);
    return pixels.some(pixel => pixel !== pixels[0]);
  }, png.toString('base64'));
  expect(hasContrast, `${button} の描画領域が単色です`).toBe(true);
}

test('起動時と心拍への移動後にボタンが画面に描画される', async ({ page }) => {
  await boot(page);
  await expectPainted(page.getByRole('button', { name: '心拍', exact: true }));
  await jump(page, '心拍');
  await expectPainted(page.getByRole('button', { name: '記録を更新', exact: true }));
});
