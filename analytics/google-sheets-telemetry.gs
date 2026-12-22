/**
 * BYD Smart Hotspot — Private Active-Car Telemetry Receiver (Google Sheets)
 *
 * วิธีตั้งค่า (ฟรี 100% / ส่วนตัวเฉพาะบัญชี Google ของคุณ):
 * 1. สร้าง Google Sheet ใหม่ 1 ไฟล์
 * 2. กดเมนู Extensions (ส่วนขยาย) -> Apps Script
 * 3. ลบโค้ดเดิมออก แล้ววางโค้ดทั้งหมดนี้ลงไป -> กด Save
 * 4. กด Deploy -> New deployment -> เลือกชนิด "Web app"
 *    - Execute as: Me (ตัวฉัน)
 *    - Who has access: Anyone (เพื่อให้แอปส่ง POST เข้ามาได้ แต่ไม่มีใครเปิดดูไฟล์ Sheet คุณได้)
 * 5. คัดลอก Web App URL (https://script.google.com/macros/s/.../exec)
 *    ไปวางใน TELEMETRY_URL ในไฟล์ UsageTelemetryManager.kt
 */

function doPost(e) {
  try {
    const raw = (e && e.postData && e.postData.contents) ? e.postData.contents : '{}';
    const data = JSON.parse(raw);

    const deviceId = String(data.deviceId || '').trim().toUpperCase();
    if (!deviceId) {
      return jsonOut({ ok: false, error: 'missing deviceId' });
    }

    const version = String(data.version || 'unknown').trim();
    const androidVer = String(data.android || '').trim();
    const sdk = String(data.sdk || '').trim();
    const model = String(data.model || '').trim();
    const today = Utilities.formatDate(new Date(), 'Asia/Bangkok', 'yyyy-MM-dd');
    const nowStr = Utilities.formatDate(new Date(), 'Asia/Bangkok', 'yyyy-MM-dd HH:mm:ss');

    const ss = SpreadsheetApp.getActiveSpreadsheet();
    let sheet = ss.getSheetByName('Devices');
    if (!sheet) {
      sheet = ss.insertSheet('Devices');
      sheet.appendRow(['Device ID', 'Version', 'Android', 'SDK', 'Model', 'First Seen', 'Last Seen Date', 'Last Updated', 'Active Days']);
    }

    const rows = sheet.getDataRange().getValues();
    let foundRow = -1;
    for (let i = 1; i < rows.length; i++) {
      if (String(rows[i][0]).trim().toUpperCase() === deviceId) {
        foundRow = i + 1;
        break;
      }
    }

    if (foundRow === -1) {
      sheet.appendRow([deviceId, version, androidVer, sdk, model, today, today, nowStr, 1]);
    } else {
      const prevDate = String(rows[foundRow - 1][6] || '');
      const prevDays = Number(rows[foundRow - 1][8] || 1);
      const nextDays = (prevDate === today) ? prevDays : prevDays + 1;
      sheet.getRange(foundRow, 2, 1, 8).setValues([[version, androidVer, sdk, model, rows[foundRow - 1][5], today, nowStr, nextDays]]);
    }

    updateSummarySheet(ss, today);
    return jsonOut({ ok: true });
  } catch (err) {
    return jsonOut({ ok: false, error: String(err) });
  }
}

function updateSummarySheet(ss, today) {
  let devSheet = ss.getSheetByName('Devices');
  const rows = devSheet.getDataRange().getValues();
  let total = 0;
  let activeToday = 0;
  const byVersion = {};

  for (let i = 1; i < rows.length; i++) {
    if (!rows[i][0]) continue;
    total++;
    if (String(rows[i][6]) === today) activeToday++;
    const v = String(rows[i][1] || 'unknown');
    byVersion[v] = (byVersion[v] || 0) + 1;
  }

  let sumSheet = ss.getSheetByName('Summary');
  if (!sumSheet) {
    sumSheet = ss.insertSheet('Summary');
  }
  sumSheet.clear();
  sumSheet.appendRow(['BYD Smart Hotspot — สรุปสถิติส่วนตัว', Utilities.formatDate(new Date(), 'Asia/Bangkok', 'yyyy-MM-dd HH:mm:ss')]);
  sumSheet.appendRow(['รถทั้งหมด (เครื่อง)', total]);
  sumSheet.appendRow(['ออนไลน์วันนี้ (' + today + ')', activeToday]);
  sumSheet.appendRow(['', '']);
  sumSheet.appendRow(['แยกตามเวอร์ชัน', 'จำนวนเครื่อง']);

  Object.keys(byVersion).sort().reverse().forEach(function(v) {
    sumSheet.appendRow(['v' + v, byVersion[v]]);
  });
}

function jsonOut(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
