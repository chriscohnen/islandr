// The hub's own address in a tunnel subnet: network + 1, as the server counts it
// (Settings.hubIp4/hubIp6). Returned with the prefix, ready for "ip addr add";
// null when the text is not a subnet.
export function hubAddress(cidr) {
  const [address, prefix, rest] = (cidr || "").trim().split("/");
  const v6 = address.includes(":");
  const bits = v6 ? 128 : 32;
  if (rest !== undefined || !/^\d{1,3}$/.test(prefix || "") || Number(prefix) > bits) return null;
  const value = v6 ? parseV6(address) : parseV4(address);
  if (value === null) return null;
  const hostBits = BigInt(bits - Number(prefix));
  const host = ((value >> hostBits) << hostBits) + 1n;
  return (v6 ? formatV6(host) : formatV4(host)) + "/" + Number(prefix);
}

function parseV4(address) {
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(address);
  if (!m || m.slice(1).some((o) => Number(o) > 255)) return null;
  return m.slice(1).reduce((v, o) => (v << 8n) + BigInt(o), 0n);
}

const formatV4 = (v) => [24n, 16n, 8n, 0n].map((s) => (v >> s) & 255n).join(".");

// The URL parser knows every spelling of an IPv6 address and writes the short one.
function parseV6(address) {
  let short;
  try {
    short = new URL("http://[" + address + "]/").hostname.slice(1, -1);
  } catch {
    return null;
  }
  const [head, tail] = short.split("::").map((part) => (part ? part.split(":") : []));
  const groups = tail ? [...head, ...Array(8 - head.length - tail.length).fill("0"), ...tail] : head;
  return groups.reduce((v, g) => (v << 16n) + BigInt("0x" + g), 0n);
}

function formatV6(v) {
  const groups = Array.from({ length: 8 }, (_, i) => ((v >> BigInt(112 - 16 * i)) & 0xffffn).toString(16));
  return new URL("http://[" + groups.join(":") + "]/").hostname.slice(1, -1);
}
