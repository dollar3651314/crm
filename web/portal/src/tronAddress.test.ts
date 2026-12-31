// crm-a-batch#3#2（#293 审查 🟡3）：门户出金前端也核 TRC20 校验和，和后端 TronChecksumTest 同一组地址
import { expect, test } from 'vitest';
import { sha256, tronChecksumOk } from './tronAddress';

const hex = (b: Uint8Array) => Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');

test('SHA-256 标准向量：空串、"abc"、跨两个分组的 56 字节', () => {
  expect(hex(sha256(new Uint8Array()))).toBe('e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855');
  expect(hex(sha256(new TextEncoder().encode('abc')))).toBe('ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
  expect(hex(sha256(new TextEncoder().encode('abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq'))))
    .toBe('248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1');
});

test('真地址过；抄错一位、两位对调、旧用例编的地址、校验和对得上但版本字节是 0x40 / 0x42、最大的 34 位都不过', () => {
  for (const ok of ['TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu', 'TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7', 'TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE', 'TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t']) {
    expect(tronChecksumOk(ok), ok).toBe(true);
  }
  const a = 'TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu';
  expect(tronChecksumOk(a.slice(0, 33) + 'v')).toBe(false);
  expect(tronChecksumOk(a.slice(0, 5) + a[6] + a[5] + a.slice(7))).toBe(false);
  expect(tronChecksumOk('Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv')).toBe(false);
  expect(tronChecksumOk('T7m4x6b48uF8FN7SCmSJJ4sWvzFyeQToyB')).toBe(false);
  expect(tronChecksumOk('TvSGvKBdZGAstEPcFc6wGKR6Bzms4hqavw')).toBe(false);
  expect(tronChecksumOk('Tzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz')).toBe(false);
});
