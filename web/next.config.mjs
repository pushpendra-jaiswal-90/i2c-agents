// The browser talks only to this Next.js server. /api/* is forwarded to the Scala API by app/api/[...path]/route.js,
// which reads I2C_API_URL on each request (a rewrite here would be fixed at build time).

/** @type {import('next').NextConfig} */
const nextConfig = {
  reactStrictMode: true,
  poweredByHeader: false,
};

export default nextConfig;
