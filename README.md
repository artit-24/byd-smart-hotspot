# BYD Smart Hotspot (Android Project)

แอปปล่อยสัญญาณ Wi-Fi Hotspot สำหรับรถ **BYD ATTO 3** และรุ่นอื่นๆ ที่ใช้ระบบ DiLink (Android)

## ฟีเจอร์หลัก
- สแกน **QR Code** เชื่อมต่อ Wi-Fi ได้ทันที (รองรับทั้งโหมด **ใช้งานต่อเนื่อง** และ **ครั้งเดียวสุ่มรหัสใหม่**)
- เลือกย่านความถี่ **2.4 GHz** และ **5 GHz**
- ตัดการทำงานอัตโนมัติเมื่อไม่มีอุปกรณ์เชื่อมต่อ **10 นาที** (ปรับได้ 1–30 นาที)
- **ป๊อบอัพวิดเจ็ตลอย (`SYSTEM_ALERT_WINDOW`)** ลากย้ายตำแหน่งไปมาได้ พร้อมปุ่มขยาย/ดู QR Code ด่วน
- **ทำงานในพื้นหลัง (`Foreground Service` + `START_STICKY`)** แม้ปิดหน้าต่างหรือเคลียร์แอปไปแล้ว
- รองรับแบบ **Hybrid**: มีสิทธิ์ ADB/Privileged จะสั่งเปิด-ปิดและอ่านอุปกรณ์อัตโนมัติ / ไม่มี ADB จะเปิดหน้าตั้งค่า Hotspot ของรถให้แทน

## วิธี Build เป็นไฟล์ APK บน GitHub Actions (ไม่ต้องลง Android Studio)
1. แตกไฟล์ `.zip` นี้ลงในเครื่อง
2. สร้าง Repository ใหม่บน GitHub (เลือกเป็น Private หรือ Public ก็ได้)
3. อัปโหลดไฟล์ทั้งหมด (รวมโฟลเดอร์ `.github/workflows/build-apk.yml`) ขึ้นไปที่ Branch `main`
4. เข้าแท็บ **Actions** บน GitHub → เลือก Workflow **Build BYD Smart Hotspot APK** → กด **Run workflow** (หรือรอระบบทำงานอัตโนมัติหลัง Push)
5. เมื่อขึ้นเครื่องหมายถูกสีเขียว ให้คลิกเข้าไปด้านในแล้วดาวน์โหลด **BYD-Smart-Hotspot-debug-apk** จากส่วน **Artifacts**
6. แตกไฟล์ที่โหลดมาจะได้ `app-debug.apk` นำไปติดตั้งบนจอรถ BYD DiLink ได้ทันที
