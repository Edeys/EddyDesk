'use strict';

function lanAddress(value) {
  if (typeof value !== 'string') return false;
  const octets = value.split('.');
  if (octets.length !== 4 || octets.some(s => !/^(0|[1-9]\d{0,2})$/.test(s) || +s > 255)) return false;
  const [a,b] = octets.map(Number);
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

function phonePermission(ip) {
  if (!lanAddress(ip)) throw new Error('Nhập IPv4 nội bộ trên điện thoại, không kèm cổng.');
  return {origins:['http://' + ip + '/*']};
}

function checkCode(code) {
  if (typeof code !== 'string' || !/^[a-f0-9]{32}$/.test(code)) {
    throw new Error('Nhập mã LAN 32 ký tự từ mục Kết nối máy tính. Không nhập SDK Token.');
  }
}
