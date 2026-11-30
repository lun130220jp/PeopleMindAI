import { json, type Route } from '../test/utils';

/** TEST-ONLY: empty answers for the background GETs every signed-in page makes (badge, job list). */
export const backgroundGets: Route = (url, init) => {
  if ((init.method ?? 'GET') !== 'GET') return undefined;
  if (url.startsWith('/api/v1/notifications')) return json({ items: [], totalElements: 0, page: 0, size: 1, unreadCount: 0 });
  if (url.startsWith('/api/v1/agent-jobs')) return json({ items: [], totalElements: 0, page: 0, size: 10 });
  return undefined;
};
