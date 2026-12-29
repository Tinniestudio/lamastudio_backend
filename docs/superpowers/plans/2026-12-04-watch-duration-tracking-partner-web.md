# Watch Duration Tracking Partner UI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Surface real watch-duration data on the partner dashboard and analytics pages in `tinniestudio-partner-web`: a polled "total watch duration" stat, a bar chart with Hour/Day/Week filtering and a fixed 24/12-bar window, a top-5-by-views list, and per-content watch time.

**Architecture:** Extends the existing dal → BFF route → hook → component layering already used by every other feature in this repo. Two new backend-facing slices (hourly analytics, top-content) follow the exact same pattern as the existing daily/weekly analytics and dashboard slices. One new shared bar-chart component reuses the _already-fetched_ daily/weekly data for its Day/Week tabs (no extra network calls) and only fetches independently for the Hour tab. A small pure-function utility computes the "latest N buckets ending now" window and zero-pads sparse backend rows onto it.

**Tech Stack:** Next.js (App Router) BFF routes, `@tanstack/react-query` (via this repo's `useApiQuery` wrapper), `recharts` (`BarChart`, already a dependency), the existing `ChartContainer`/`Tabs`/`Card` UI primitives.

**No frontend test framework in this repo** (confirmed: no `vitest`/`jest`, no `test` script in `package.json`) every task's verification step is `npx tsc --noEmit` (type correctness) plus a manual check, not an automated test run. This mirrors how every other feature in this codebase is verified.

**Backend contracts this plan depends on** (already implemented, tested, and committed in the `server` repo see `docs/superpowers/plans/2026-11-27-watch-duration-tracking-backend.md`):

- `GET /analytics/partners/me/hourly?from&to` and `GET /analytics/contents/{id}/hourly?from&to` both `from`/`to` required, ISO-8601 instant strings, returning `{ totalWatchTimeSeconds: number, hourly: [{ contentId, hourStart, watchTimeSeconds }] }`.
- `AnalyticsSummaryResponse`/`WeeklyAnalyticsSummaryResponse` (existing daily/weekly endpoints) now also carry `totalWatchTimeSeconds: number`.
- `GET /partners/dashboard` now also returns `totalWatchDurationSeconds: number`.
- `GET /partners/contents/top?limit=5` new, returns a plain array of `PartnerContentResponse` (not paginated), sorted by all-time `viewCount` descending.
- `PartnerContentResponse` (and the admin-facing `ContentResponse`, not used by this app) now also carries `watchTimeSeconds: number`.

---

## File Structure

New files:

- `src/app/api/analytics/contents/[id]/hourly/route.ts`
- `src/app/api/analytics/partners/me/hourly/route.ts`
- `src/app/api/partners/contents/top/route.ts`
- `src/features/analytics/dal/get-content-analytics-hourly.ts`
- `src/features/analytics/dal/get-partner-analytics-hourly.ts`
- `src/features/dashboard/dal/get-top-content.ts`
- `src/features/analytics/utils/build-bucket-window.ts`
- `src/hooks/use-breakpoint.ts`
- `src/features/analytics/components/WatchDurationBarChart.tsx`
- `src/features/dashboard/components/TopContentList.tsx`

Modified files:

- `src/types/content.type.ts`, `src/types/dashboard.type.ts`, `src/types/analytics.type.ts`
- `src/lib/constant/analytics.endpoint.ts`, `src/lib/constant/partner.endpoint.ts`
- `src/features/analytics/hook/key.ts`, `src/features/analytics/hook/query.ts`
- `src/features/dashboard/hook/key.ts`, `src/features/dashboard/hook/query.ts`
- `src/features/dashboard/components/DashboardContent.tsx`
- `src/features/analytics/components/AnalyticsView.tsx`, `AnalyticsSummaryTiles.tsx`, `PartnerAnalyticsPageClient.tsx`, `ContentAnalyticsPageClient.tsx`
- `src/features/content/components/ContentTable.tsx`

---

### Task 1: Types and endpoint constants

**Files:**

- Modify: `src/types/content.type.ts`
- Modify: `src/types/dashboard.type.ts`
- Modify: `src/types/analytics.type.ts`
- Modify: `src/lib/constant/analytics.endpoint.ts`
- Modify: `src/lib/constant/partner.endpoint.ts`

- [ ] **Step 1: `content.type.ts` add `watchTimeSeconds` to `PartnerContentResponse`**

Right after the existing `viewCount: number;` line:

```typescript
viewCount: number;
watchTimeSeconds: number;
```

- [ ] **Step 2: `dashboard.type.ts` add `totalWatchDurationSeconds`**

```typescript
export interface PartnerDashboardStats {
  publishedContentCount: number;
  contentInReview: number;
  activeUploads: number;
  totalViewCount: number;
  totalWatchDurationSeconds: number;
}
```

- [ ] **Step 3: `analytics.type.ts` add `totalWatchTimeSeconds` and the new hourly types**

Replace the full file:

```typescript
// Mirrors the backend's analytics DTOs (modules/analytics/dto/). No
// revenue/monetary field anywhere here, and none must ever be added
// CLAUDE.md Batch 13 #5/#6: gross revenue/earnings stay admin-only
// everywhere. The only revenue-bearing type (AdminRevenueAnalyticsResponse)
// is intentionally not modeled here at all  this app never calls that
// admin-only endpoint.

export interface ContentAnalyticsDailyDto {
  contentId: string;
  analyticsDate: string; // yyyy-MM-dd
  views: number | null;
  uniqueViewers: number | null;
  completions: number | null;
  watchTimeSeconds: number | null;
}

export interface ContentAnalyticsWeeklyDto {
  contentId: string;
  weekStartDate: string; // yyyy-MM-dd, Monday of the ISO week
  views: number | null;
  uniqueViewers: number | null;
  completions: number | null;
  watchTimeSeconds: number | null;
}

export interface ContentAnalyticsHourlyDto {
  contentId: string;
  hourStart: string; // ISO-8601 instant, truncated to the hour
  watchTimeSeconds: number | null;
}

export interface AnalyticsSummaryResponse {
  totalViews: number;
  totalCompletions: number;
  totalUniqueViewers: number;
  totalWatchTimeSeconds: number;
  avgWatchTimeSeconds: number;
  daily: ContentAnalyticsDailyDto[];
}

export interface WeeklyAnalyticsSummaryResponse {
  totalViews: number;
  totalCompletions: number;
  totalUniqueViewers: number;
  totalWatchTimeSeconds: number;
  avgWatchTimeSeconds: number;
  weekly: ContentAnalyticsWeeklyDto[];
}

export interface HourlyAnalyticsSummaryResponse {
  totalWatchTimeSeconds: number;
  hourly: ContentAnalyticsHourlyDto[];
}

// from/to are yyyy-MM-dd  omitted means the backend applies its own default
// window (last 30 days for daily, last 12 weeks for weekly).
export interface AnalyticsDateRangeParams {
  from?: string;
  to?: string;
}

// Unlike AnalyticsDateRangeParams, both are REQUIRED ISO-8601 instant
// strings  the hourly endpoints have no server-side default window (the
// caller always computes "latest N buckets ending now", see
// features/analytics/utils/build-bucket-window.ts).
export interface AnalyticsHourlyRangeParams {
  from: string;
  to: string;
}
```

- [ ] **Step 4: `analytics.endpoint.ts` add hourly routes**

```typescript
// /weekly variants have no CSV option on the backend (format= doesn't exist
// on those routes)  no WEEKLY export entry here on purpose, see
// AnalyticsExportButton (only rendered on the daily view).
export const ANALYTICS_ENDPOINT = {
  BACKEND: {
    PARTNER: "/analytics/partners/me",
    PARTNER_WEEKLY: "/analytics/partners/me/weekly",
    PARTNER_HOURLY: "/analytics/partners/me/hourly",
    CONTENT: (id: string) => `/analytics/contents/${id}`,
    CONTENT_WEEKLY: (id: string) => `/analytics/contents/${id}/weekly`,
    CONTENT_HOURLY: (id: string) => `/analytics/contents/${id}/hourly`,
  },
  BFF: {
    PARTNER: "/api/analytics/partners/me",
    PARTNER_WEEKLY: "/api/analytics/partners/me/weekly",
    PARTNER_HOURLY: "/api/analytics/partners/me/hourly",
    PARTNER_EXPORT: "/api/analytics/partners/me/export",
    CONTENT: (id: string) => `/api/analytics/contents/${id}`,
    CONTENT_WEEKLY: (id: string) => `/api/analytics/contents/${id}/weekly`,
    CONTENT_HOURLY: (id: string) => `/api/analytics/contents/${id}/hourly`,
    CONTENT_EXPORT: (id: string) => `/api/analytics/contents/${id}/export`,
  },
} as const;
```

- [ ] **Step 5: `partner.endpoint.ts` add the top-content route**

```typescript
export const PARTNER_ENDPOINT = {
  BACKEND: {
    DASHBOARD: "/partners/dashboard",
    APPLICATIONS: "/partners/applications",
    PROFILE: "/partners/profile",
    CONTENTS: "/partners/contents",
    CONTENT: (id: string) => `/partners/contents/${id}`,
    TOP_CONTENT: "/partners/contents/top",
  },
  BFF: {
    DASHBOARD: "/api/partners/dashboard",
    APPLICATIONS: "/api/partners/applications",
    PROFILE: "/api/partners/profile",
    CONTENTS: "/api/partners/contents",
    CONTENT: (id: string) => `/api/partners/contents/${id}`,
    TOP_CONTENT: "/api/partners/contents/top",
  },
} as const;
```

- [ ] **Step 6: Verify types compile**

Run: `npx tsc --noEmit`
Expected: Errors at every existing call site that constructs these types/endpoints positionally would show here there should be none, since every change so far is purely additive (new optional-free fields with no existing object literal needing them, new constant keys). If you see errors, they mean some file already destructures `ANALYTICS_ENDPOINT`/`PARTNER_ENDPOINT` assuming an exhaustive key set (e.g. a `satisfies` check) read the error and fix that file, don't change the constants back.

- [ ] **Step 7: Commit**

```bash
git add src/types/content.type.ts src/types/dashboard.type.ts src/types/analytics.type.ts \
        src/lib/constant/analytics.endpoint.ts src/lib/constant/partner.endpoint.ts
git commit -m "feat: add watch-duration types and hourly/top-content endpoint constants"
```

---

### Task 2: Hourly analytics BFF routes, dal, hooks

**Files:**

- Create: `src/app/api/analytics/contents/[id]/hourly/route.ts`
- Create: `src/app/api/analytics/partners/me/hourly/route.ts`
- Create: `src/features/analytics/dal/get-content-analytics-hourly.ts`
- Create: `src/features/analytics/dal/get-partner-analytics-hourly.ts`
- Modify: `src/features/analytics/hook/key.ts`
- Modify: `src/features/analytics/hook/query.ts`

- [ ] **Step 1: Write the partner-scope dal**

```typescript
// src/features/analytics/dal/get-partner-analytics-hourly.ts
import { backendFetch } from "@/lib/server/backend-fetch";
import { ANALYTICS_ENDPOINT } from "@/lib/constant";
import type {
  AnalyticsHourlyRangeParams,
  ApiResponse,
  HourlyAnalyticsSummaryResponse,
} from "@/types";

export function getPartnerAnalyticsHourlyDal(
  cookieHeader: string | null,
  params: AnalyticsHourlyRangeParams,
): Promise<ApiResponse<HourlyAnalyticsSummaryResponse>> {
  return backendFetch<HourlyAnalyticsSummaryResponse>(cookieHeader, {
    url: ANALYTICS_ENDPOINT.BACKEND.PARTNER_HOURLY,
    params: { from: params.from, to: params.to },
  });
}
```

- [ ] **Step 2: Write the content-scope dal**

```typescript
// src/features/analytics/dal/get-content-analytics-hourly.ts
import { backendFetch } from "@/lib/server/backend-fetch";
import { ANALYTICS_ENDPOINT } from "@/lib/constant";
import type {
  AnalyticsHourlyRangeParams,
  ApiResponse,
  HourlyAnalyticsSummaryResponse,
} from "@/types";

export function getContentAnalyticsHourlyDal(
  cookieHeader: string | null,
  contentId: string,
  params: AnalyticsHourlyRangeParams,
): Promise<ApiResponse<HourlyAnalyticsSummaryResponse>> {
  return backendFetch<HourlyAnalyticsSummaryResponse>(cookieHeader, {
    url: ANALYTICS_ENDPOINT.BACKEND.CONTENT_HOURLY(contentId),
    params: { from: params.from, to: params.to },
  });
}
```

- [ ] **Step 3: Write the two BFF routes**

```typescript
// src/app/api/analytics/partners/me/hourly/route.ts
import { getPartnerAnalyticsHourlyDal } from "@/features/analytics/dal/get-partner-analytics-hourly";
import { buildProxyResponse, getCookieHeader } from "@/lib/server/bff";

export async function GET(req: Request) {
  const url = new URL(req.url);
  const resp = await getPartnerAnalyticsHourlyDal(getCookieHeader(req), {
    from: url.searchParams.get("from") ?? "",
    to: url.searchParams.get("to") ?? "",
  });
  return buildProxyResponse(resp);
}
```

```typescript
// src/app/api/analytics/contents/[id]/hourly/route.ts
import { getContentAnalyticsHourlyDal } from "@/features/analytics/dal/get-content-analytics-hourly";
import { buildProxyResponse, getCookieHeader } from "@/lib/server/bff";

export async function GET(
  req: Request,
  { params }: { params: Promise<{ id: string }> },
) {
  const { id } = await params;
  const url = new URL(req.url);
  const resp = await getContentAnalyticsHourlyDal(getCookieHeader(req), id, {
    from: url.searchParams.get("from") ?? "",
    to: url.searchParams.get("to") ?? "",
  });
  return buildProxyResponse(resp);
}
```

(The `{ params: Promise<{ id: string }> }` shape matches this Next.js version's async dynamic route params check `src/app/api/analytics/contents/[id]/route.ts` if this doesn't match; mirror whatever that file does exactly, since it's the same `[id]` segment.)

- [ ] **Step 4: Add hook keys**

In `src/features/analytics/hook/key.ts`, add two entries:

```typescript
import type {
  AnalyticsDateRangeParams,
  AnalyticsHourlyRangeParams,
} from "@/types";

export const analyticsKeys = {
  partner: (params: AnalyticsDateRangeParams) =>
    ["analytics", "partner", params] as const,
  partnerWeekly: (params: AnalyticsDateRangeParams) =>
    ["analytics", "partner", "weekly", params] as const,
  partnerHourly: (params: AnalyticsHourlyRangeParams) =>
    ["analytics", "partner", "hourly", params] as const,
  content: (id: string, params: AnalyticsDateRangeParams) =>
    ["analytics", "content", id, params] as const,
  contentWeekly: (id: string, params: AnalyticsDateRangeParams) =>
    ["analytics", "content", id, "weekly", params] as const,
  contentHourly: (id: string, params: AnalyticsHourlyRangeParams) =>
    ["analytics", "content", id, "hourly", params] as const,
};
```

- [ ] **Step 5: Add the two hooks**

In `src/features/analytics/hook/query.ts`, add after `withRange` (keep everything else in the file unchanged):

```typescript
function withHourlyRange(
  base: string,
  params: AnalyticsHourlyRangeParams,
): string {
  const search = new URLSearchParams({ from: params.from, to: params.to });
  return `${base}?${search.toString()}`;
}
```

And add after `useContentAnalyticsWeekly` (the last function in the file):

```typescript
export function usePartnerAnalyticsHourly(
  params: AnalyticsHourlyRangeParams,
  options?: { enabled?: boolean },
) {
  return useApiQuery(
    analyticsKeys.partnerHourly(params),
    () =>
      bffFetch<HourlyAnalyticsSummaryResponse>(
        withHourlyRange(ANALYTICS_ENDPOINT.BFF.PARTNER_HOURLY, params),
      ),
    { staleTime: STANDARD_STALE_TIME, enabled: options?.enabled ?? true },
  );
}

export function useContentAnalyticsHourly(
  contentId: string,
  params: AnalyticsHourlyRangeParams,
  options?: { enabled?: boolean },
) {
  return useApiQuery(
    analyticsKeys.contentHourly(contentId, params),
    () =>
      bffFetch<HourlyAnalyticsSummaryResponse>(
        withHourlyRange(
          ANALYTICS_ENDPOINT.BFF.CONTENT_HOURLY(contentId),
          params,
        ),
      ),
    {
      staleTime: STANDARD_STALE_TIME,
      enabled: Boolean(contentId) && (options?.enabled ?? true),
    },
  );
}
```

Update the top-of-file type import to include `AnalyticsHourlyRangeParams` and `HourlyAnalyticsSummaryResponse`:

```typescript
import type {
  AnalyticsDateRangeParams,
  AnalyticsHourlyRangeParams,
  AnalyticsSummaryResponse,
  HourlyAnalyticsSummaryResponse,
  WeeklyAnalyticsSummaryResponse,
} from "@/types";
```

- [ ] **Step 6: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

- [ ] **Step 7: Commit**

```bash
git add src/app/api/analytics/contents/\[id\]/hourly/route.ts \
        src/app/api/analytics/partners/me/hourly/route.ts \
        src/features/analytics/dal/get-content-analytics-hourly.ts \
        src/features/analytics/dal/get-partner-analytics-hourly.ts \
        src/features/analytics/hook/key.ts \
        src/features/analytics/hook/query.ts
git commit -m "feat: add hourly watch-duration dal/BFF/hooks"
```

---

### Task 3: Top-content BFF route, dal, hook

**Files:**

- Create: `src/app/api/partners/contents/top/route.ts`
- Create: `src/features/dashboard/dal/get-top-content.ts`
- Modify: `src/features/dashboard/hook/key.ts`
- Modify: `src/features/dashboard/hook/query.ts`

- [ ] **Step 1: Write the dal**

```typescript
// src/features/dashboard/dal/get-top-content.ts
import { backendFetch } from "@/lib/server/backend-fetch";
import { PARTNER_ENDPOINT } from "@/lib/constant";
import type { ApiResponse, PartnerContentResponse } from "@/types";

export function getTopContentDal(
  cookieHeader: string | null,
  limit: number,
): Promise<ApiResponse<PartnerContentResponse[]>> {
  return backendFetch<PartnerContentResponse[]>(cookieHeader, {
    url: PARTNER_ENDPOINT.BACKEND.TOP_CONTENT,
    params: { limit },
  });
}
```

- [ ] **Step 2: Write the BFF route**

```typescript
// src/app/api/partners/contents/top/route.ts
import { getTopContentDal } from "@/features/dashboard/dal/get-top-content";
import { buildProxyResponse, getCookieHeader } from "@/lib/server/bff";

export async function GET(req: Request) {
  const url = new URL(req.url);
  const limit = Number(url.searchParams.get("limit") ?? "5");
  const resp = await getTopContentDal(getCookieHeader(req), limit);
  return buildProxyResponse(resp);
}
```

- [ ] **Step 3: Add the hook key**

In `src/features/dashboard/hook/key.ts`:

```typescript
export const dashboardKeys = {
  all: ["partner-dashboard"] as const,
  topContent: (limit: number) =>
    ["partner-dashboard", "top-content", limit] as const,
};
```

- [ ] **Step 4: Add the hook**

In `src/features/dashboard/hook/query.ts`, add the import and a new export (keep `fetchDashboard`/`useDashboard` as-is for now Task 7 modifies `useDashboard` itself):

```typescript
import { bffFetch, useApiQuery } from "@/hooks/api-hooks";
import { PARTNER_ENDPOINT } from "@/lib/constant";
import type { PartnerContentResponse, PartnerDashboardStats } from "@/types";
import { dashboardKeys } from "./key";

const STANDARD_STALE_TIME = 45 * 1000;

async function fetchDashboard(): Promise<PartnerDashboardStats> {
  return bffFetch<PartnerDashboardStats>(PARTNER_ENDPOINT.BFF.DASHBOARD);
}

export function useDashboard() {
  return useApiQuery(dashboardKeys.all, fetchDashboard, {
    staleTime: STANDARD_STALE_TIME,
  });
}

export function useTopContent(limit: number) {
  return useApiQuery(
    dashboardKeys.topContent(limit),
    () =>
      bffFetch<PartnerContentResponse[]>(
        `${PARTNER_ENDPOINT.BFF.TOP_CONTENT}?limit=${limit}`,
      ),
    { staleTime: STANDARD_STALE_TIME },
  );
}
```

- [ ] **Step 5: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

- [ ] **Step 6: Commit**

```bash
git add src/app/api/partners/contents/top/route.ts \
        src/features/dashboard/dal/get-top-content.ts \
        src/features/dashboard/hook/key.ts \
        src/features/dashboard/hook/query.ts
git commit -m "feat: add top-content dal/BFF/hook"
```

---

### Task 4: Breakpoint hook and bucket-window utility

**Files:**

- Create: `src/hooks/use-breakpoint.ts`
- Create: `src/features/analytics/utils/build-bucket-window.ts`

- [ ] **Step 1: Write the breakpoint hook**

```typescript
// src/hooks/use-breakpoint.ts
"use client";

import { useEffect, useState } from "react";

// Matches --breakpoint-md (768px) in src/app/globals.css  Tailwind's own
// `md:` prefix resolves to the same value. Kept as a literal here (not
// imported from CSS) since this hook needs the raw pixel value for a JS
// matchMedia listener, not a class  if globals.css's --breakpoint-md ever
// changes, update this constant to match.
const DESKTOP_QUERY = "(min-width: 768px)";

/**
 * True on viewports >= 768px (Tailwind's `md`). Defaults to true before the
 * first effect runs (assume desktop pre-hydration) to avoid a layout flash on
 * the common case; corrects itself on mount and live-updates on resize.
 */
export function useIsDesktop(): boolean {
  const [isDesktop, setIsDesktop] = useState(true);

  useEffect(() => {
    const mql = window.matchMedia(DESKTOP_QUERY);
    setIsDesktop(mql.matches);
    const listener = (e: MediaQueryListEvent) => setIsDesktop(e.matches);
    mql.addEventListener("change", listener);
    return () => mql.removeEventListener("change", listener);
  }, []);

  return isDesktop;
}
```

- [ ] **Step 2: Write the bucket-window utility**

```typescript
// src/features/analytics/utils/build-bucket-window.ts

// Computes "the latest N buckets ending now" for the watch-duration bar
// chart's Hour/Day/Week filter  see the Watch Duration Tracking design spec
// (docs/superpowers/specs/2026-11-27-watch-duration-tracking-design.md,
// Section 3): a fixed bar count (24 desktop / 12 mobile), never a
// user-pickable date range.
//
// Bucket identity is tracked as epoch milliseconds (bucketTimestamps), not as
// a formatted string, so that joining against backend rows never depends on
// exact string formatting matching (e.g. Date#toISOString() always includes
// milliseconds; the backend's Instant serialization may not)  both sides
// are parsed to a number before comparing.

export interface BucketWindow {
  /** Request param for the backend  ISO instant for hourly, yyyy-MM-dd for day/week. */
  from: string;
  to: string;
  /** Epoch ms, ascending, length === barCount. The join key for fillBuckets. */
  bucketTimestamps: number[];
}

const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;

function toDateKey(ms: number): string {
  const d = new Date(ms);
  const y = d.getUTCFullYear();
  const m = String(d.getUTCMonth() + 1).padStart(2, "0");
  const day = String(d.getUTCDate()).padStart(2, "0");
  return `${y}-${m}-${day}`;
}

export function buildHourlyWindow(
  barCount: number,
  now: Date = new Date(),
): BucketWindow {
  const currentHourMs = Math.floor(now.getTime() / HOUR_MS) * HOUR_MS;
  const bucketTimestamps: number[] = [];
  for (let i = barCount - 1; i >= 0; i--) {
    bucketTimestamps.push(currentHourMs - i * HOUR_MS);
  }
  return {
    from: new Date(bucketTimestamps[0]).toISOString(),
    to: now.toISOString(),
    bucketTimestamps,
  };
}

export function buildDailyWindow(
  barCount: number,
  now: Date = new Date(),
): BucketWindow {
  const todayMidnightMs = Date.UTC(
    now.getUTCFullYear(),
    now.getUTCMonth(),
    now.getUTCDate(),
  );
  const bucketTimestamps: number[] = [];
  for (let i = barCount - 1; i >= 0; i--) {
    bucketTimestamps.push(todayMidnightMs - i * DAY_MS);
  }
  return {
    from: toDateKey(bucketTimestamps[0]),
    to: toDateKey(todayMidnightMs),
    bucketTimestamps,
  };
}

export function buildWeeklyWindow(
  barCount: number,
  now: Date = new Date(),
): BucketWindow {
  const todayMidnightMs = Date.UTC(
    now.getUTCFullYear(),
    now.getUTCMonth(),
    now.getUTCDate(),
  );
  const day = now.getUTCDay(); // 0=Sun..6=Sat
  const diffToMonday = day === 0 ? -6 : 1 - day;
  const currentMondayMs = todayMidnightMs + diffToMonday * DAY_MS;
  const bucketTimestamps: number[] = [];
  for (let i = barCount - 1; i >= 0; i--) {
    bucketTimestamps.push(currentMondayMs - i * 7 * DAY_MS);
  }
  return {
    from: toDateKey(bucketTimestamps[0]),
    to: toDateKey(todayMidnightMs),
    bucketTimestamps,
  };
}

/**
 * Zero-pads sparse backend rows (already mapped to {timestamp, value} by the
 * caller) onto the full expected bucket-timestamp list for the window, so
 * the chart always renders exactly `barCount` bars rather than gaps for
 * quiet buckets.
 */
export function fillBuckets(
  bucketTimestamps: number[],
  rows: Array<{ timestamp: number; value: number }>,
): number[] {
  const byTimestamp = new Map(rows.map((r) => [r.timestamp, r.value]));
  return bucketTimestamps.map((ts) => byTimestamp.get(ts) ?? 0);
}
```

- [ ] **Step 3: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

Manual spot-check (run once in a scratch Node REPL or a temporary `console.log`, then remove it there's no test runner to assert this automatically):

```typescript
import { buildDailyWindow } from "./src/features/analytics/utils/build-bucket-window";
console.log(buildDailyWindow(3, new Date("2026-12-04T15:00:00Z")));
// Expect bucketTimestamps for 2026-12-02, 2026-12-03, 2026-12-04 (3 entries, ascending),
// from: "2026-12-02", to: "2026-12-04"
```

- [ ] **Step 4: Commit**

```bash
git add src/hooks/use-breakpoint.ts src/features/analytics/utils/build-bucket-window.ts
git commit -m "feat: add useIsDesktop hook and chart bucket-window utility"
```

---

### Task 5: `WatchDurationBarChart` component

**Files:**

- Create: `src/features/analytics/components/WatchDurationBarChart.tsx`

- [ ] **Step 1: Write the component**

```tsx
"use client";

import { useState } from "react";
import { Bar, BarChart, CartesianGrid, XAxis, YAxis } from "recharts";

import {
  ChartContainer,
  ChartTooltip,
  ChartTooltipContent,
  type ChartConfig,
} from "@/components/ui/chart";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { useIsDesktop } from "@/hooks/use-breakpoint";
import type {
  ContentAnalyticsDailyDto,
  ContentAnalyticsWeeklyDto,
} from "@/types";
import { useContentAnalyticsHourly, usePartnerAnalyticsHourly } from "../hook";
import {
  buildDailyWindow,
  buildHourlyWindow,
  buildWeeklyWindow,
  fillBuckets,
} from "../utils/build-bucket-window";

type Unit = "hour" | "day" | "week";

interface WatchDurationBarChartProps {
  scope: { type: "partner" } | { type: "content"; contentId: string };
  /** Already-fetched daily/weekly rows from the page's own AnalyticsSummaryResponse/
   *  WeeklyAnalyticsSummaryResponse query  reused here instead of re-fetching, since
   *  the Day/Week tabs need exactly the same data the rest of the page already has. */
  dailyRows: ContentAnalyticsDailyDto[];
  weeklyRows: ContentAnalyticsWeeklyDto[];
}

const chartConfig: ChartConfig = {
  watchTimeSeconds: { label: "Watch time", color: "var(--chart-1)" },
};

function formatHours(seconds: number): string {
  return `${(seconds / 3600).toFixed(1)}h`;
}

function tickLabel(ts: number, unit: Unit): string {
  const d = new Date(ts);
  if (unit === "hour") return `${String(d.getUTCHours()).padStart(2, "0")}:00`;
  return `${String(d.getUTCMonth() + 1).padStart(2, "0")}/${String(d.getUTCDate()).padStart(2, "0")}`;
}

export function WatchDurationBarChart({
  scope,
  dailyRows,
  weeklyRows,
}: WatchDurationBarChartProps) {
  const [unit, setUnit] = useState<Unit>("day");
  const isDesktop = useIsDesktop();
  const barCount = isDesktop ? 24 : 12;

  const hourlyWindow = buildHourlyWindow(barCount);
  const dailyWindow = buildDailyWindow(barCount);
  const weeklyWindow = buildWeeklyWindow(barCount);

  // Both hourly hooks are always called (Rules of Hooks  never call a hook
  // conditionally); `enabled` controls which one actually fetches.
  const partnerHourly = usePartnerAnalyticsHourly(
    { from: hourlyWindow.from, to: hourlyWindow.to },
    { enabled: unit === "hour" && scope.type === "partner" },
  );
  const contentHourly = useContentAnalyticsHourly(
    scope.type === "content" ? scope.contentId : "",
    { from: hourlyWindow.from, to: hourlyWindow.to },
    { enabled: unit === "hour" && scope.type === "content" },
  );
  const hourlyRows =
    (scope.type === "partner" ? partnerHourly.data : contentHourly.data)
      ?.hourly ?? [];

  let bucketTimestamps: number[];
  let values: number[];

  if (unit === "hour") {
    bucketTimestamps = hourlyWindow.bucketTimestamps;
    values = fillBuckets(
      bucketTimestamps,
      hourlyRows.map((r) => ({
        timestamp: Date.parse(r.hourStart),
        value: r.watchTimeSeconds ?? 0,
      })),
    );
  } else if (unit === "day") {
    bucketTimestamps = dailyWindow.bucketTimestamps;
    values = fillBuckets(
      bucketTimestamps,
      dailyRows.map((r) => ({
        timestamp: Date.parse(`${r.analyticsDate}T00:00:00Z`),
        value: r.watchTimeSeconds ?? 0,
      })),
    );
  } else {
    bucketTimestamps = weeklyWindow.bucketTimestamps;
    values = fillBuckets(
      bucketTimestamps,
      weeklyRows.map((r) => ({
        timestamp: Date.parse(`${r.weekStartDate}T00:00:00Z`),
        value: r.watchTimeSeconds ?? 0,
      })),
    );
  }

  const data = bucketTimestamps.map((ts, i) => ({
    label: tickLabel(ts, unit),
    watchTimeSeconds: values[i],
  }));

  return (
    <div className="space-y-tls-sm">
      <Tabs value={unit} onValueChange={(v) => setUnit(v as Unit)}>
        <TabsList>
          <TabsTrigger value="hour">Hour</TabsTrigger>
          <TabsTrigger value="day">Day</TabsTrigger>
          <TabsTrigger value="week">Week</TabsTrigger>
        </TabsList>
      </Tabs>
      <ChartContainer config={chartConfig} className="w-full">
        <BarChart data={data} margin={{ left: 12, right: 12 }}>
          <CartesianGrid vertical={false} />
          <XAxis
            dataKey="label"
            tickLine={false}
            axisLine={false}
            tickMargin={8}
            minTickGap={16}
          />
          <YAxis
            tickLine={false}
            axisLine={false}
            width={40}
            tickFormatter={(v: number) => formatHours(v)}
          />
          <ChartTooltip
            content={
              <ChartTooltipContent
                formatter={(value) => formatHours(Number(value))}
              />
            }
          />
          <Bar
            dataKey="watchTimeSeconds"
            fill="var(--color-watchTimeSeconds)"
            radius={4}
          />
        </BarChart>
      </ChartContainer>
    </div>
  );
}
```

- [ ] **Step 2: Verify**

Run: `npx tsc --noEmit`
Expected: no errors. (This component isn't rendered anywhere yet Tasks 7-8 wire it in. If `tsc` is clean, the component itself is structurally sound; full behavior is checked once it's actually mounted.)

- [ ] **Step 3: Commit**

```bash
git add src/features/analytics/components/WatchDurationBarChart.tsx
git commit -m "feat: add WatchDurationBarChart with hour/day/week windowing"
```

---

### Task 6: `TopContentList` component

**Files:**

- Create: `src/features/dashboard/components/TopContentList.tsx`

- [ ] **Step 1: Write the component**

```tsx
"use client";

import { ImageIcon } from "lucide-react";

import { Card, CardContent } from "@/components/ui/card";
import { Spinner } from "@/components/ui/spinner";
import { useTopContent } from "../hook";

export function TopContentList() {
  const { data, isLoading } = useTopContent(5);

  if (isLoading) {
    return (
      <div className="flex min-h-32 items-center justify-center">
        <Spinner className="size-6 text-white/40" />
      </div>
    );
  }

  if (!data || data.length === 0) {
    return (
      <Card className="border-white/5 bg-white/5">
        <CardContent className="py-tls-lg text-center text-white/40">
          No published content yet.
        </CardContent>
      </Card>
    );
  }

  return (
    <Card className="border-white/5 bg-white/5 backdrop-blur-md">
      <CardContent className="space-y-tls-sm">
        <h3 className="text-sm font-medium text-white/60">
          Top content by views
        </h3>
        <ol className="space-y-tls-xs">
          {data.map((content, index) => (
            <li
              key={content.id}
              className="flex items-center justify-between gap-tls-sm"
            >
              <div className="flex min-w-0 items-center gap-tls-sm">
                <span className="w-5 text-sm text-white/40">{index + 1}</span>
                {content.posterUrl ? (
                  // eslint-disable-next-line @next/next/no-img-element -- arbitrary storage-backed URL, see ImageUploadField precedent
                  <img
                    src={content.posterUrl}
                    alt=""
                    className="size-8 shrink-0 rounded object-cover"
                  />
                ) : (
                  <ImageIcon className="size-8 shrink-0 text-white/20" />
                )}
                <span className="truncate text-sm text-tls-neutral">
                  {content.title}
                </span>
              </div>
              <span className="shrink-0 text-sm tabular-nums text-white/70">
                {content.viewCount.toLocaleString()}
              </span>
            </li>
          ))}
        </ol>
      </CardContent>
    </Card>
  );
}
```

- [ ] **Step 2: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

- [ ] **Step 3: Commit**

```bash
git add src/features/dashboard/components/TopContentList.tsx
git commit -m "feat: add TopContentList component"
```

---

### Task 7: Wire the dashboard

**Files:**

- Modify: `src/features/dashboard/hook/query.ts`
- Modify: `src/features/dashboard/components/DashboardContent.tsx`

- [ ] **Step 1: Add dashboard polling**

In `src/features/dashboard/hook/query.ts`, change `useDashboard`:

```typescript
const STANDARD_STALE_TIME = 45 * 1000;
// Watch Duration Tracking design spec: dashboard totals refresh every ~4 min
// (middle of the spec's 3-5 min range), not only on staleTime-triggered refetch.
const DASHBOARD_POLL_INTERVAL = 4 * 60 * 1000;

export function useDashboard() {
  return useApiQuery(dashboardKeys.all, fetchDashboard, {
    staleTime: STANDARD_STALE_TIME,
    refetchInterval: DASHBOARD_POLL_INTERVAL,
  });
}
```

(Leave `fetchDashboard` and `useTopContent` from Task 3 as they are only `useDashboard`'s options object changes.)

- [ ] **Step 2: Rewrite `DashboardContent.tsx`**

```tsx
"use client";

import { AlertCircle } from "lucide-react";

import { Card, CardContent } from "@/components/ui/card";
import { StatePage } from "@/components/layout/StatePage";
import { Spinner } from "@/components/ui/spinner";
import { WatchDurationBarChart } from "@/features/analytics/components/WatchDurationBarChart";
import {
  usePartnerAnalytics,
  usePartnerAnalyticsWeekly,
} from "@/features/analytics/hook";
import { useDashboard } from "../hook";
import { TopContentList } from "./TopContentList";

const STATS: Array<{
  key:
    | "publishedContentCount"
    | "contentInReview"
    | "activeUploads"
    | "totalViewCount";
  label: string;
}> = [
  { key: "publishedContentCount", label: "Published content" },
  { key: "contentInReview", label: "In review" },
  { key: "activeUploads", label: "Active uploads" },
  { key: "totalViewCount", label: "Total views" },
];

function formatWatchDuration(seconds: number): string {
  const hrs = Math.floor(seconds / 3600);
  const mins = Math.round((seconds % 3600) / 60);
  return hrs > 0 ? `${hrs}h ${mins}m` : `${mins}m`;
}

export function DashboardContent() {
  const { data, isLoading, isError, refetch } = useDashboard();
  // Feeds WatchDurationBarChart's Day/Week tabs  same two queries
  // PartnerAnalyticsPageClient already uses, reused here rather than
  // re-fetched a second way.
  const daily = usePartnerAnalytics({});
  const weekly = usePartnerAnalyticsWeekly({});

  if (isLoading) {
    return (
      <div className="flex min-h-[40vh] items-center justify-center">
        <Spinner className="size-6 text-white/40" />
      </div>
    );
  }

  if (isError || !data) {
    return (
      <StatePage
        icon={AlertCircle}
        title="Couldn't load the dashboard"
        description="Something went wrong fetching your stats. Try again."
        action={{ label: "Retry", onClick: () => refetch() }}
      />
    );
  }

  return (
    <div className="space-y-tls-lg">
      {/* UI_CONSTITUTION.md §0  stats render as content cards (ambient glass), the same visual language as browsing the platform, not generic KPI tiles. */}
      <dl className="grid grid-cols-2 gap-tls-md sm:grid-cols-5">
        {STATS.map(({ key, label }) => (
          <Card
            key={key}
            className="border-white/5 bg-white/5 backdrop-blur-md transition-all duration-300 hover:border-tls-secondary/30 hover:bg-white/10"
          >
            <CardContent>
              <dt className="text-sm text-white/60">{label}</dt>
              <dd className="mt-tls-xs font-manrope text-2xl font-semibold text-tls-neutral">
                {data[key]}
              </dd>
            </CardContent>
          </Card>
        ))}
        <Card className="border-white/5 bg-white/5 backdrop-blur-md transition-all duration-300 hover:border-tls-secondary/30 hover:bg-white/10">
          <CardContent>
            <dt className="text-sm text-white/60">Total watch duration</dt>
            <dd className="mt-tls-xs font-manrope text-2xl font-semibold text-tls-neutral">
              {formatWatchDuration(data.totalWatchDurationSeconds)}
            </dd>
          </CardContent>
        </Card>
      </dl>

      <div className="grid gap-tls-md lg:grid-cols-3">
        <div className="lg:col-span-2">
          <WatchDurationBarChart
            scope={{ type: "partner" }}
            dailyRows={daily.data?.daily ?? []}
            weeklyRows={weekly.data?.weekly ?? []}
          />
        </div>
        <TopContentList />
      </div>
    </div>
  );
}
```

- [ ] **Step 3: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

Manual check: start the dev server (`npm run dev`), open `/dashboard`, confirm:

- 5 stat tiles render (including "Total watch duration").
- The bar chart renders with a Day/Week/Hour tab switcher; Day/Week show real bars if there's existing daily/weekly data, Hour tab triggers a visible network request to `/api/analytics/partners/me/hourly`.
- "Top content by views" list renders (or the empty state if no published content).
- In React Query Devtools (or the Network tab), confirm the dashboard query has a ~4 min refetch interval (or just inspect `dashboardKeys.all`'s query in devtools for `refetchInterval`).

- [ ] **Step 4: Commit**

```bash
git add src/features/dashboard/hook/query.ts src/features/dashboard/components/DashboardContent.tsx
git commit -m "feat: surface watch duration, bar chart, and top content on the dashboard"
```

---

### Task 8: Wire the analytics pages (partner + per-content)

**Files:**

- Modify: `src/features/analytics/components/AnalyticsSummaryTiles.tsx`
- Modify: `src/features/analytics/components/AnalyticsView.tsx`
- Modify: `src/features/analytics/components/PartnerAnalyticsPageClient.tsx`
- Modify: `src/features/analytics/components/ContentAnalyticsPageClient.tsx`

- [ ] **Step 1: `AnalyticsSummaryTiles.tsx` add the total-watch-time tile**

```tsx
import { Card, CardContent } from "@/components/ui/card";

interface AnalyticsSummaryTilesProps {
  totalViews: number;
  totalCompletions: number;
  totalUniqueViewers: number;
  totalWatchTimeSeconds: number;
  avgWatchTimeSeconds: number;
}

function formatAvgWatchTime(seconds: number): string {
  if (!seconds) return "0m";
  const mins = Math.floor(seconds / 60);
  const secs = Math.round(seconds % 60);
  return mins > 0 ? `${mins}m ${secs}s` : `${secs}s`;
}

function formatTotalWatchTime(seconds: number): string {
  if (!seconds) return "0m";
  const hrs = Math.floor(seconds / 3600);
  const mins = Math.round((seconds % 3600) / 60);
  return hrs > 0 ? `${hrs}h ${mins}m` : `${mins}m`;
}

// UI_CONSTITUTION.md §0  same ambient-glass stat-tile pattern as
// features/dashboard/DashboardContent.tsx, kept identical rather than
// reinvented so the two stat surfaces feel like one design language.
export function AnalyticsSummaryTiles({
  totalViews,
  totalCompletions,
  totalUniqueViewers,
  totalWatchTimeSeconds,
  avgWatchTimeSeconds,
}: AnalyticsSummaryTilesProps) {
  const tiles = [
    { label: "Total views", value: totalViews.toLocaleString() },
    { label: "Completions", value: totalCompletions.toLocaleString() },
    { label: "Unique viewers", value: totalUniqueViewers.toLocaleString() },
    {
      label: "Total watch time",
      value: formatTotalWatchTime(totalWatchTimeSeconds),
    },
    {
      label: "Avg. watch time",
      value: formatAvgWatchTime(avgWatchTimeSeconds),
    },
  ];

  return (
    <dl className="grid grid-cols-2 gap-tls-md sm:grid-cols-5">
      {tiles.map((tile) => (
        <Card
          key={tile.label}
          className="border-white/5 bg-white/5 backdrop-blur-md transition-all duration-300 hover:border-tls-secondary/30 hover:bg-white/10"
        >
          <CardContent>
            <dt className="text-sm text-white/60">{tile.label}</dt>
            <dd className="mt-tls-xs font-manrope text-2xl font-semibold text-tls-neutral">
              {tile.value}
            </dd>
          </CardContent>
        </Card>
      ))}
    </dl>
  );
}
```

- [ ] **Step 2: `AnalyticsView.tsx` add `scope` prop and render the bar chart**

```tsx
"use client";

import { AlertCircle } from "lucide-react";
import { useState } from "react";

import { StatePage } from "@/components/layout/StatePage";
import { Spinner } from "@/components/ui/spinner";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import type {
  AnalyticsSummaryResponse,
  WeeklyAnalyticsSummaryResponse,
} from "@/types";
import { aggregateByDate } from "../utils/aggregate-by-date";
import { AnalyticsChart } from "./AnalyticsChart";
import { AnalyticsExportButton } from "./AnalyticsExportButton";
import { AnalyticsSummaryTiles } from "./AnalyticsSummaryTiles";
import { WatchDurationBarChart } from "./WatchDurationBarChart";

interface QueryLike<T> {
  data?: T;
  isLoading: boolean;
  isError: boolean;
  refetch: () => void;
}

interface AnalyticsViewProps {
  daily: QueryLike<AnalyticsSummaryResponse>;
  weekly: QueryLike<WeeklyAnalyticsSummaryResponse>;
  exportHref: string;
  scope: { type: "partner" } | { type: "content"; contentId: string };
}

// Shared by both the partner-aggregate and per-content analytics pages
// the Daily/Weekly toggle, tiles, chart, and export-button layout is
// identical between them; only which query hooks feed it (and now, which
// `scope` the watch-duration bar chart uses for its Hour tab) differs  see
// PartnerAnalyticsPageClient / ContentAnalyticsPageClient.
export function AnalyticsView({
  daily,
  weekly,
  exportHref,
  scope,
}: AnalyticsViewProps) {
  const [granularity, setGranularity] = useState<"daily" | "weekly">("daily");
  const active = granularity === "daily" ? daily : weekly;

  if (active.isLoading) {
    return (
      <div className="flex min-h-[40vh] items-center justify-center">
        <Spinner className="size-6 text-white/40" />
      </div>
    );
  }

  if (active.isError || !active.data) {
    return (
      <StatePage
        icon={AlertCircle}
        title="Couldn't load analytics"
        description="Something went wrong fetching this data. Try again."
        action={{ label: "Retry", onClick: () => active.refetch() }}
      />
    );
  }

  const points = aggregateByDate(
    granularity === "daily" ? daily.data!.daily : weekly.data!.weekly,
  );

  return (
    <div className="space-y-tls-lg">
      <div className="flex flex-col gap-tls-sm sm:flex-row sm:items-center sm:justify-between">
        <Tabs
          value={granularity}
          onValueChange={(v) => setGranularity(v as "daily" | "weekly")}
        >
          <TabsList>
            <TabsTrigger value="daily">Daily</TabsTrigger>
            <TabsTrigger value="weekly">Weekly</TabsTrigger>
          </TabsList>
        </Tabs>
        {granularity === "daily" && <AnalyticsExportButton href={exportHref} />}
      </div>

      <AnalyticsSummaryTiles
        totalViews={active.data.totalViews}
        totalCompletions={active.data.totalCompletions}
        totalUniqueViewers={active.data.totalUniqueViewers}
        totalWatchTimeSeconds={active.data.totalWatchTimeSeconds}
        avgWatchTimeSeconds={active.data.avgWatchTimeSeconds}
      />

      <AnalyticsChart data={points} />

      <WatchDurationBarChart
        scope={scope}
        dailyRows={daily.data?.daily ?? []}
        weeklyRows={weekly.data?.weekly ?? []}
      />
    </div>
  );
}
```

- [ ] **Step 3: `PartnerAnalyticsPageClient.tsx` pass `scope`**

```tsx
"use client";

import { ANALYTICS_ENDPOINT } from "@/lib/constant";
import { usePartnerAnalytics, usePartnerAnalyticsWeekly } from "../hook";
import { AnalyticsView } from "./AnalyticsView";

export function PartnerAnalyticsPageClient() {
  const daily = usePartnerAnalytics({});
  const weekly = usePartnerAnalyticsWeekly({});

  return (
    <AnalyticsView
      daily={daily}
      weekly={weekly}
      exportHref={ANALYTICS_ENDPOINT.BFF.PARTNER_EXPORT}
      scope={{ type: "partner" }}
    />
  );
}
```

- [ ] **Step 4: `ContentAnalyticsPageClient.tsx` pass `scope`**

```tsx
"use client";

import Link from "next/link";
import { ArrowLeft } from "lucide-react";

import { useContent } from "@/features/content/hook";
import { ANALYTICS_ENDPOINT } from "@/lib/constant";
import { useContentAnalytics, useContentAnalyticsWeekly } from "../hook";
import { AnalyticsView } from "./AnalyticsView";

export function ContentAnalyticsPageClient({
  contentId,
}: {
  contentId: string;
}) {
  const { data: content } = useContent(contentId);
  const daily = useContentAnalytics(contentId, {});
  const weekly = useContentAnalyticsWeekly(contentId, {});

  return (
    <div className="space-y-tls-lg">
      <div>
        <Link
          href={`/content`}
          className="inline-flex items-center gap-1 text-sm text-white/40 hover:text-white/70"
        >
          <ArrowLeft className="size-4" />
          Back to content
        </Link>
        <h1 className="mt-tls-xs font-manrope text-2xl font-bold text-tls-neutral">
          {content?.title ?? "Content analytics"}
        </h1>
      </div>

      <AnalyticsView
        daily={daily}
        weekly={weekly}
        exportHref={ANALYTICS_ENDPOINT.BFF.CONTENT_EXPORT(contentId)}
        scope={{ type: "content", contentId }}
      />
    </div>
  );
}
```

- [ ] **Step 5: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

Manual check: `npm run dev`, visit `/analytics` (partner-aggregate) and `/content/<some-id>/analytics` (per-content) confirm the 5th tile ("Total watch time") appears on both, and the watch-duration bar chart renders below the existing line chart on both pages, with its Hour tab fetching from the correct scoped endpoint (partner vs content check the Network tab URL).

- [ ] **Step 6: Commit**

```bash
git add src/features/analytics/components/AnalyticsSummaryTiles.tsx \
        src/features/analytics/components/AnalyticsView.tsx \
        src/features/analytics/components/PartnerAnalyticsPageClient.tsx \
        src/features/analytics/components/ContentAnalyticsPageClient.tsx
git commit -m "feat: surface total watch time and the watch-duration bar chart on analytics pages"
```

---

### Task 9: `ContentTable.tsx` watch-time column

**Files:**

- Modify: `src/features/content/components/ContentTable.tsx`

- [ ] **Step 1: Add a `formatDuration`-style helper and the column**

Add a new helper right after the existing `formatDuration` function:

```typescript
function formatWatchTime(seconds: number): string {
  if (!seconds) return "";
  const hrs = Math.floor(seconds / 3600);
  const mins = Math.round((seconds % 3600) / 60);
  return hrs > 0 ? `${hrs}h ${mins}m` : `${mins}m`;
}
```

Add a new column right after the existing `viewCount` column in the `columns` array:

```typescript
    {
      accessorKey: "viewCount",
      header: ({ column }) => <SortableHeader column={column} label="Views" />,
      cell: ({ row }) => <span className="tabular-nums text-white/70">{row.original.viewCount.toLocaleString()}</span>,
    },
    {
      accessorKey: "watchTimeSeconds",
      header: ({ column }) => <SortableHeader column={column} label="Watch time" />,
      cell: ({ row }) => <span className="tabular-nums text-white/70">{formatWatchTime(row.original.watchTimeSeconds)}</span>,
    },
```

Don't change anything else in the file `durationSeconds`, `actions`, and every other column stay exactly as they are.

- [ ] **Step 2: Verify**

Run: `npx tsc --noEmit`
Expected: no errors.

Note on sorting: this adds `watchTimeSeconds` as a sortable column header using the same `SortableHeader` pattern as `viewCount`/`durationSeconds`. Per the existing comment in this file ("the backend's Pageable `?sort=` param takes one field"), clicking this new header will send `sort=watchTimeSeconds,asc|desc` to `GET /partners/contents`. The backend's `listContents` already accepts an arbitrary `Pageable` with any sortable `Content` field `watchTimeSeconds` is a real column on that entity (Task 3 of the backend plan), so this works without any backend change. Manually confirm: open `/content`, click the new "Watch time" column header, and check the Network tab request URL actually includes `sort=watchTimeSeconds,...` and the table reorders accordingly.

- [ ] **Step 3: Commit**

```bash
git add src/features/content/components/ContentTable.tsx
git commit -m "feat: add watch-time column to the content table"
```

---

## Self-Review Notes

- **Spec coverage:** per-content/partner watch duration (Task 1 types, Task 9 table column, Task 8 tiles), polled dashboard total (Task 7), bar chart with hour/day/week filter and fixed 24/12-bar windowing (Tasks 4-5, wired in Tasks 7-8), top-5-by-views (Tasks 3, 6, 7). All of Section 3 of the design spec is covered by this plan.
- **Type consistency:** `AnalyticsHourlyRangeParams` (Task 1) is used identically by the dal (Task 2), the hook signatures (Task 2), and `WatchDurationBarChart` (Task 5) same two required string fields throughout, no drift. `WatchDurationBarChartProps.scope`'s two-variant shape (`{ type: "partner" }` / `{ type: "content"; contentId: string }`) is defined once in Task 5 and consumed identically by both call sites in Tasks 7 and 8.
- **Placeholder scan:** no TBD/TODO. The one explicitly-manual step (Task 4's bucket-window spot check) is called out as manual because there's no test runner in this repo, not silently skipped.
- **No new network overhead beyond what's necessary:** Day/Week tabs on the bar chart reuse each page's already-fetched daily/weekly query data (Task 5's `dailyRows`/`weeklyRows` props) only the Hour tab triggers a dedicated fetch, and only while that tab is actually selected (`enabled` gating in Task 2's hooks).
