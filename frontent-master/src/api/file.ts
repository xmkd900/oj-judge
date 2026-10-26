import request, { BaseResponse, unwrap } from "@/api/request";

/** 复用 auth.ts 的响应约定 */
export type { BaseResponse };

/**
 * 上传头像（第一阶段：临时预览）。
 *
 * 后端把文件存为 MinIO 里的<b>临时</b>对象并返回预览 URL，此时头像<b>还没生效</b>：
 * 用户点「保存」时，把这个 URL 放进 updateMy 的 userAvatar 字段，后端才会转正并写库。
 * 一直没保存的临时对象会被后端定时任务按 TTL 自动清理 ——
 * 这保证了"传了图但没保存"不会在存储里留下垃圾。
 *
 * 用 FormData 走 multipart，axios 会自动带 boundary，
 * 注意不要手动设 Content-Type（设了反而会丢 boundary 导致后端解析不了）。
 *
 * @returns 临时预览地址（转正后的正式地址由保存接口的刷新流程带回）
 */
export async function uploadAvatar(file: File): Promise<string> {
  const form = new FormData();
  form.append("file", file);
  const res = await request.post<BaseResponse<string>>("/api/user/avatar", form);
  return unwrap(res.data);
}
