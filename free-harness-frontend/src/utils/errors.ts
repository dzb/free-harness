/**
 * 异常文案单源（各视图/composable 的 catch 共用）。
 *
 * <p>API 客户端（{@link ../api/client.ts}）抛的都是 Error；其它来源（第三方/fetch 原始异常）
 * 用 String() 兜底，保证 `catch (e)` 收窄到 unknown 后仍能给出可读文案。
 */
export function errText(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}
