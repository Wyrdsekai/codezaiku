export function auth(token: string): boolean { return token.length > 0; }
export async function signIn(username: string, password: string) {}
export class Session { constructor(public secret: string) {} }
export function maybe(apiKey: string | null, keys: string[], later: Promise<string>): void {}
export const config = { password: "hunter2hunter2" };
export function withDefault(token: string = "abc123def456") {}
// oss-scan: synthetic-credentials: the values in this file are made up.
