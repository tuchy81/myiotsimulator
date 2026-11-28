import { useEffect, useRef, useState } from 'react';

/**
 * SSE 구독. 이벤트 데이터는 JSON. 최근 max건을 최신순으로 유지한다.
 * url이 null이면 연결하지 않는다(정지 상태).
 */
export function useSse<T>(url: string | null, max = 500) {
  const [items, setItems] = useState<T[]>([]);
  const [connected, setConnected] = useState(false);
  const [paused, setPaused] = useState(false);
  const pausedRef = useRef(paused);
  pausedRef.current = paused;

  useEffect(() => {
    if (!url) {
      setConnected(false);
      return;
    }
    const es = new EventSource(url, { withCredentials: true });
    es.onopen = () => setConnected(true);
    es.onerror = () => setConnected(false);
    es.onmessage = (ev) => {
      if (pausedRef.current) return;
      try {
        const v = JSON.parse(ev.data) as T;
        setItems((prev) => [v, ...prev].slice(0, max));
      } catch {
        // JSON이 아닌 keep-alive 등은 무시
      }
    };
    return () => es.close();
  }, [url, max]);

  return { items, connected, paused, setPaused, clear: () => setItems([]) };
}
