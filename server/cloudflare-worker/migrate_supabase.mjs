/**
 * سكريبت تصدير ونقل القنوات من Supabase إلى Cloudflare D1 مع دعم الـ Pagination الكامل
 * الاستخدام:
 *   node migrate_supabase.mjs <SUPABASE_URL> <SUPABASE_KEY>
 */

import { execSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const supabaseUrl = process.argv[2];
const supabaseKey = process.argv[3];

if (!supabaseUrl || !supabaseKey) {
  console.log("❌ خطأ: يرجى تمرير رابط ومفتاح Supabase كمعاملات:");
  console.log("   node migrate_supabase.mjs https://xyz.supabase.co your_anon_or_service_key");
  process.exit(1);
}

const cleanUrl = supabaseUrl.replace(/\/+$/, "");

async function migrate() {
  console.log("📡 جاري سحب جميع القنوات من Supabase مع الـ Pagination...");
  const allRows = [];
  let offset = 0;
  const batchSize = 1000;

  while (true) {
    const rangeHeader = `${offset}-${offset + batchSize - 1}`;
    console.log(`  🔄 جلب النطاق: ${rangeHeader}...`);
    const endpoint = `${cleanUrl}/rest/v1/channels?select=*`;

    const res = await fetch(endpoint, {
      headers: {
        apikey: supabaseKey,
        Authorization: `Bearer ${supabaseKey}`,
        Range: rangeHeader,
        Prefer: "count=exact"
      }
    });

    if (!res.ok) {
      console.error(`❌ فشل الاتصال بـ Supabase: HTTP ${res.status} ${res.statusText}`);
      const text = await res.text();
      console.error(text);
      process.exit(1);
    }

    const rows = await res.json();
    if (!Array.isArray(rows) || rows.length === 0) {
      break;
    }

    allRows.push(...rows);
    if (rows.length < batchSize) {
      break;
    }
    offset += batchSize;
  }

  if (allRows.length === 0) {
    console.log("ℹ️ لا توجد قنوات مسجلة في جدول channels على Supabase.");
    return;
  }

  console.log(`✅ تم جلب جميع السجلات بنجاح! الإجمالي الحقيقي: ${allRows.length} سجل.`);

  let sql = "";
  let validCount = 0;
  for (const r of allRows) {
    const channelId = r.channel_id;
    if (!channelId) continue;
    const username = (r.username || "").replace(/'/g, "''");
    const status = (r.status || "allowed").replace(/'/g, "''");
    const banReason = (r.ban_reason || "").replace(/'/g, "''");
    const confidence = typeof r.confidence_score === "number" ? r.confidence_score : 0.0;
    const evidence = (r.evidence_summary || "").replace(/'/g, "''");
    const reviewedBy = (r.reviewed_by || "AI").replace(/'/g, "''");
    const updatedAt = r.updated_at ? Number(r.updated_at) : Date.now();

    sql += `INSERT INTO channels (channel_id, username, status, ban_reason, confidence_score, evidence_summary, reviewed_by, updated_at) VALUES (${channelId}, '${username}', '${status}', '${banReason}', ${confidence}, '${evidence}', '${reviewedBy}', ${updatedAt}) ON CONFLICT(channel_id) DO UPDATE SET username=excluded.username, status=excluded.status, ban_reason=excluded.ban_reason, confidence_score=excluded.confidence_score, evidence_summary=excluded.evidence_summary, reviewed_by=excluded.reviewed_by, updated_at=excluded.updated_at;\n`;
    validCount++;
  }

  const sqlPath = path.join(__dirname, "migration.sql");
  fs.writeFileSync(sqlPath, sql, "utf-8");
  console.log(`📝 تم تجهيز ملف SQL يحتوي على ${validCount} عملية إدراج/تحديث.`);

  console.log("🚀 جاري ضخ السجلات كاملة إلى Cloudflare D1...");
  try {
    execSync("wrangler d1 execute puregram-channels-db --remote --file=migration.sql -y", {
      cwd: __dirname,
      stdio: "inherit"
    });
    console.log(`\n🎉 اكتمل نقل جميع القنوات (${validCount} قناة) بنجاح تام إلى Cloudflare D1!`);
  } catch (err) {
    console.error("❌ خطأ أثناء تنفيذ Wrangler D1 execute:", err.message);
  } finally {
    if (fs.existsSync(sqlPath)) {
      fs.unlinkSync(sqlPath);
    }
  }
}

migrate();
