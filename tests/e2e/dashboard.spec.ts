import { expect, test } from '@playwright/test';
import { boot, click, jump, reveal, setDate } from './compose.js';

test('24時間の記録・期間移動・URL復元・日時入力', async ({ page }, info) => {
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  await boot(page);
  await expect(page.getByText(/Emulatorの架空データ/)).toBeVisible();
  await expect(page.getByRole('img', { name: /心拍の1分平均/ })).toHaveCount(1);
  const current = page.url();
  await click(page, page.getByRole('button', { name: '前の期間', exact: true }));
  await expect(page).not.toHaveURL(current);
  const previous = page.url();
  await boot(page, previous);
  await expect(page).toHaveURL(previous);
  await click(page, page.getByRole('button', { name: '日時を指定する', exact: true }));
  const start = new URL(page.url()).searchParams.get('from')!;
  // The fixture has a gap every day from 11:00 to 11:30 JST. Put the
  // midpoint inside that gap on both viewports regardless of the run time.
  const day = new Date(Date.parse(start) + 9 * 3_600_000).toISOString().slice(0, 10);
  await setDate(page, '開始日時（JST）', `${day} 10:03`);
  await setDate(page, '終了日時（JST）', `${day} 12:33`);
  await click(page, page.getByRole('button', { name: '表示する', exact: true }));
  await expect(page).toHaveURL(/from=[^&]*%3A03%3A00/);
  await jump(page, '心拍');
  const chart = page.getByRole('img', { name: /心拍の1分平均/ });
  await expect(chart).toHaveCount(1);
  await click(page, chart);
  await expect(page.getByText('データなし · 取得できた分 0 / 1', { exact: true })).toHaveCount(1);
  await click(page, chart, 0.75);
  await expect(page.getByText(/^平均 .* bpm · 最小 /)).toHaveCount(1);
  await page.screenshot({ path: `.cache/previews/compose-heart-${info.project.name}.png` });
  expect(errors).toEqual([]);
});

test('未同期の状態では架空の値を作らない', async ({ page }) => {
  await page.route('**/api/v1/timeseries?*', async route => {
    if (new URL(route.request().url()).searchParams.get('metric') !== 'heart-rate') { await route.continue(); return; }
    const body = await (await route.fetch()).json();
    await route.fulfill({ json: { ...body, points: body.points.map((p: object) => ({ ...p, value: null })),
      summary: { avg: null, min: null, max: null, availableMinutes: 0, totalMinutes: 1440, latest: null },
      status: { ...body.status, state: 'not-synced', lastSuccessAt: null, dataThrough: null } } });
  });
  await boot(page);
  await jump(page, '心拍');
  await expect(page.getByText('まだ記録がありません', { exact: true })).toBeVisible();
  await expect(page.getByText('—', { exact: true })).toHaveCount(4);
  await expect(page.getByRole('img', { name: /心拍の1分平均/ })).toHaveCount(0);
});

test('DB障害をデータなしとせず、再試行で復帰する', async ({ page }) => {
  let fail = true;
  await page.route('**/api/v1/timeseries?*', route => fail && new URL(route.request().url()).searchParams.get('metric') === 'heart-rate'
    ? route.fulfill({ status: 503, json: { error: { code: 'storage-unavailable' } } }) : route.continue());
  await boot(page);
  await jump(page, '心拍');
  await expect(page.getByText('心拍の記録を読み取れません。再試行してください。', { exact: true })).toBeVisible();
  fail = false;
  await click(page, page.getByRole('button', { name: '心拍を再試行', exact: true }));
  await expect(page.getByRole('img', { name: /心拍の1分平均/ })).toHaveCount(1);
});

test('7・30・90日、粒度、履歴復元と保存境界', async ({ page, isMobile }, info) => {
  await boot(page);
  for (const [days, resolution, label] of [[7, '5m', '5分'], [30, '1h', '1時間'], [90, '1d', '1日（JST）']] as const) {
    await jump(page, '期間');
    const response = page.waitForResponse(r => new URL(r.url()).searchParams.get('metric') === 'heart-rate');
    await click(page, page.getByRole('button', { name: `${days}日`, exact: true }));
    const body = await (await response).json();
    expect(body.resolution).toBe(resolution);
    expect(body.points.length).toBeLessThanOrEqual(4096);
    expect(body.summary.availableMinutes).toBeGreaterThan(0);
    await jump(page, '心拍');
    await expect(page.getByRole('img', { name: `心拍の${label}平均と最小・最大のグラフ`, exact: true })).toHaveCount(1);
  }
  await jump(page, '期間');
  const daily = page.url();
  await click(page, page.getByRole('button', { name: '前の期間', exact: true }));
  await expect(page).toHaveURL(daily);
  await click(page, page.getByRole('button', { name: '次の期間', exact: true }));
  await expect(page).toHaveURL(daily);
  // Reload a range away from the moving retention boundary: a saved 90-day
  // boundary legitimately expires when the wall clock advances one minute.
  await click(page, page.getByRole('button', { name: '7日', exact: true }));
  const weekly = page.url();
  await boot(page, weekly);
  await expect(page).toHaveURL(weekly);
  await jump(page, '心拍');
  const dropdown = await reveal(page, page.getByLabel('心拍の表示粒度', { exact: true }));
  await click(page, page.getByLabel('心拍の表示粒度', { exact: true }));
  await click(page, page.getByRole('button', { name: '1分', exact: true }));
  // CMP-10623 freezes the semantics tree after a Popup closes in Compose 1.12.2.
  // Inspect the error screenshot, reopen at the unchanged anchor, then reload
  // after selecting a valid value before querying the main semantics again.
  // https://youtrack.jetbrains.com/issue/CMP-10623
  await page.screenshot({ path: `.cache/previews/compose-resolution-error-${info.project.name}.png` });
  expect(new URL(page.url()).searchParams.get('resolution')).toBe('auto');
  if (isMobile) await page.touchscreen.tap(dropdown.x, dropdown.y);
  else await page.mouse.click(dropdown.x, dropdown.y);
  const response = page.waitForResponse(r => new URL(r.url()).searchParams.get('metric') === 'heart-rate' &&
    new URL(r.url()).searchParams.get('resolution') === '1h');
  await click(page, page.getByRole('button', { name: '1時間', exact: true }));
  expect((await (await response).json()).resolution).toBe('1h');
  await expect(page).toHaveURL(/resolution=1h/);
  const hourly = page.url();
  await boot(page, hourly);
  await jump(page, '心拍');
  await expect(page.getByRole('img', { name: /心拍の1時間平均/ })).toHaveCount(1);
  await jump(page, '期間');
  await click(page, page.getByRole('button', { name: '前の期間', exact: true }));
  await expect(page).not.toHaveURL(hourly);
  await page.goBack();
  await expect(page).toHaveURL(hourly);
  await jump(page, '心拍');
  await expect(page.getByRole('img', { name: /心拍の1時間平均/ })).toHaveCount(1);
});

test('共通の表示期間を全指標に適用し、履歴で復元する', async ({ page }) => {
  await boot(page);
  await expect(page.getByRole('img', { name: /心拍の1分平均/ })).toHaveCount(1);
  const initialUrl = page.url(), initialFrom = new URL(initialUrl).searchParams.get('from');
  const responses = ['heart-rate', 'sleep', 'steps'].map(metric => page.waitForResponse(response => {
    const url = new URL(response.url());
    return response.ok() && url.searchParams.get('from') !== initialFrom &&
      (metric === 'sleep' ? url.pathname === '/api/v1/sleep' : url.pathname === '/api/v1/timeseries' && url.searchParams.get('metric') === metric);
  }));
  await click(page, page.getByRole('button', { name: '7日', exact: true }));
  const range = new URL(page.url()).searchParams;
  for (const response of await Promise.all(responses)) {
    const query = new URL(response.url()).searchParams;
    expect(query.get('from')).toBe(range.get('from'));
    expect(query.get('to')).toBe(range.get('to'));
  }
  await page.goBack();
  await expect(page).toHaveURL(initialUrl);
  await expect(page.getByRole('img', { name: /心拍の1分平均/ })).toHaveCount(1);
});
