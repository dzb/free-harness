/**
 * 测试环境补丁：jsdom 没有 ResizeObserver / matchMedia，
 * naive-ui 的 Select / Popper / Collapse 在挂载时会用到。
 */

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

if (!('ResizeObserver' in globalThis)) {
  ;(globalThis as unknown as { ResizeObserver: unknown }).ResizeObserver = ResizeObserverStub
}

// jsdom 未实现滚动 API；聊天面板的 scrollDown 会调用
if (typeof Element !== 'undefined') {
  const proto = Element.prototype as unknown as Record<string, unknown>
  if (typeof proto.scrollTo !== 'function') proto.scrollTo = () => {}
  if (typeof proto.scrollIntoView !== 'function') proto.scrollIntoView = () => {}
}

if (typeof window !== 'undefined' && typeof window.matchMedia !== 'function') {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  })
}
