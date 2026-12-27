Bước 1: Khởi động trọn gói trong 1 PowerShell (không cần mở riêng từng cửa sổ Master / Worker / UI)

Chạy cùng 1 lệnh trên cả máy A 
===================================================
.\scripts\run-all.ps1 -StorageMode dual -SqlitePath "D:\My_PBL4.db"
.\scripts\run-all.ps1 -StorageMode wal
===================================================



Bước 2: Kết nối 1 lượt toàn bộ Worker đang hoạt động giữa A và B (hai chiều)
Chiều máy B → Master máy A (chạy 1 lệnh trên máy B):
===================================================
powershell
.\scripts\connect-workers.ps1 -ToMaster 26.212.222.230
===================================================
(Thêm -OpenUI để tự mở luôn giao diện chung http://<IP_MAY_A>:5173 trên máy B.)



Chiều ngược lại: Master A → các Worker ở máy B (chạy 1 lệnh trên máy A):
===================================================
powershell
.\scripts\connect-workers.ps1 -FromPeer 26.154.107.197
===================================================



Master A chủ động kết nối tới máy B (qua REST API :8080, đồng thời có fallback quét TCP trực tiếp cổng Worker nếu máy B chỉ chạy Worker), kéo toàn bộ Worker đang chạy ở máy B (kể cả batch bật thêm từ Web UI) về Master A và xác thực TCP hai chiều (PING/PONG + REGISTER_ACK).

Đưa toàn bộ Worker máy hiện tại quay lại Master cục bộ (localhost):
===================================================
powershell
.\scripts\connect-workers.ps1 -Local
===================================================

Đảo vai trò (Master B ↔ Worker máy A): dùng cùng 2 lệnh trên theo chiều tương ứng.

Tắt toàn bộ Master, Workers và Web UI:
===================================================
powershell
.\scripts\stop-all.ps1
===================================================

Mở Firewall 2 chiều nhanh (chạy 1 lần bằng PowerShell Run as Administrator trên A và B nếu chưa mở cổng):
===================================================
powershell
.\scripts\setup-lan-firewall.ps1 -PeerAddress '<IP_MAY_DOI_TAC>'
===================================================

Lưu ý khi đồng bộ sang máy B: Nhớ chép/pull cùng bản mã nguồn & file target/distributed-task-scheduling-1.0.0.jar vừa build sang máy B để hai máy dùng cùng giao thức RETARGET_MASTER.















































# Chạy cụm nhiều laptop qua Radmin VPN

Hướng dẫn này dùng mô hình **Master luôn ở máy A**, Worker chạy trên A và B, một giao diện web do A phục vụ cho người dùng của cả hai máy. Hệ thống gộp Worker theo ID duy nhất vào một cụm chung; người dùng có thể đổi tên hiển thị và tạm dừng/bật lại từng Worker online.

## 1. Nối hai máy bằng Radmin VPN

1. Trên A tạo mạng Radmin VPN riêng và đặt mật khẩu.
2. Trên B tham gia đúng mạng đó.
3. Xác nhận hai máy xuất hiện trong danh sách thành viên và dùng chức năng Ping của Radmin để kiểm tra A↔B.
4. Trên mỗi máy chạy `ipconfig` và ghi lại IPv4 của card **Radmin VPN**. Không dùng `127.0.0.1`, địa chỉ Wi-Fi, VMware hoặc địa chỉ của card VPN khác.

Tham khảo [hướng dẫn chính thức của Radmin VPN](https://www.radmin-vpn.com/help/). Địa chỉ Radmin của mỗi máy có thể thay đổi theo mạng; các lệnh phía dưới dùng `<IP_A_RADMIN>` và `<IP_B_RADMIN>` làm chỗ thay thế.

## 2. Chuẩn bị cùng phiên bản chương trình

Trên A, tại thư mục dự án:

```powershell
mvn clean package
Get-FileHash -Algorithm SHA256 .\target\distributed-task-scheduling-1.0.0.jar
```

Trên Windows, dừng Master/Worker cũ chạy từ JAR trong `target` bằng `Ctrl+C` trước khi build; nếu không, JVM có thể khóa JAR khiến Maven `clean` thất bại.

Chép sang B cùng JAR và thư mục `scripts` (giữ cấu trúc thư mục như trên A). Đối chiếu SHA256 để chắc chắn hai máy dùng đúng cùng bản. B cần Java 21 trở lên; không cần Maven nếu chỉ chạy JAR đã chép.

## 3. Mở các cổng cần thiết (1 lệnh hoặc thủ công)

Các cổng mặc định (dùng chung cho cả hai máy A và B):

| Máy | Cổng vào | Dùng cho |
|---|---:|---|
| A và B | TCP 5000 | Master nhận Worker, heartbeat và kết quả. |
| A và B | TCP 8080 | REST API (Web UI & lệnh kéo/chuyển Worker hai chiều). |
| A và B | TCP 5173 | Web UI được phục vụ tới trình duyệt A và B. |
| A và B | TCP 5101–5264 | Các Worker cục bộ và batch mở từ UI; Master gọi ngược tới Worker. |

**Cách nhanh (1 lệnh trên PowerShell Run as Administrator ở cả A và B):**

```powershell
# Trên máy A (thay <IP_B_RADMIN> bằng IP Radmin thật của B, hoặc bỏ -PeerAddress để mở cho dải Radmin 26.0.0.0/8)
.\scripts\setup-lan-firewall.ps1 -PeerAddress '<IP_B_RADMIN>'

# Trên máy B
.\scripts\setup-lan-firewall.ps1 -PeerAddress '<IP_A_RADMIN>'
```

*(Hoặc mở thủ công bằng `New-NetFirewallRule` cho đúng IP Radmin của máy đối tác. Không tắt toàn bộ firewall; không mở các cổng này ra Internet công cộng.)*

Kiểm tra đường TCP trước khi chạy demo:

```powershell
# Từ B tới Master A
Test-NetConnection '<IP_A_RADMIN>' -Port 5000
Test-NetConnection '<IP_A_RADMIN>' -Port 8080
Test-NetConnection '<IP_A_RADMIN>' -Port 5173

# Từ A tới API và Worker đầu tiên trên B
Test-NetConnection '<IP_B_RADMIN>' -Port 8080
Test-NetConnection '<IP_B_RADMIN>' -Port 5101
```

`TcpTestSucceeded : True` chỉ xác nhận cổng nhận kết nối; điều kiện Worker kết nối hoàn chỉnh là log/kết quả báo `REGISTERED` / `ONLINE` và Worker xuất hiện ở giao diện.

## 4. Khởi động nhanh trong 1 PowerShell & Kết nối 2 chiều (Khuyên dùng)

**Bước 1 — Chạy cùng 1 câu lệnh trên CẢ máy A và máy B** (tại thư mục dự án, chỉ cần 1 cửa sổ PowerShell duy nhất):

```powershell
.\scripts\run-all.ps1
```

Trên mỗi máy, script tự động khởi chạy **Master (`:5000` / API `:8080`) + cụm Worker cục bộ (`5101–5103`) + Web UI (`:5173`)** ở chế độ nền và **mở thẳng trình duyệt vào `http://localhost:5173`** để demo ngay, đồng thời in sẵn IP Radmin của máy đó.

**Bước 2 — Kết nối 1 lượt toàn bộ Worker đang hoạt động giữa A và B chỉ bằng 1 câu lệnh** (ngay trong cùng cửa sổ PowerShell đó, không cần khởi động lại Worker hay mở thêm PowerShell):

- **Chiều máy B → Master máy A** (chạy trên **máy B**):
  ```powershell
  .\scripts\connect-workers.ps1 -ToMaster '<IP_A_RADMIN>' -OpenUI
  ```
  Toàn bộ Worker đang hoạt động trên máy B (bao gồm cả Worker khởi động ban đầu lẫn các batch tạo thêm từ Web UI) sẽ lập tức chuyển sang Master A và tự động nhận diện IP Radmin của máy B.

- **Chiều ngược lại: từ Master A → các Worker ở máy B** (chạy trên **máy A**):
  ```powershell
  .\scripts\connect-workers.ps1 -FromPeer '<IP_B_RADMIN>'
  ```
  Master A chủ động kết nối sang máy B (qua HTTP API `:8080`, và tự động fallback quét TCP trực tiếp cổng Worker nếu máy B chỉ chạy Worker không bật Master B), kéo toàn bộ Worker đang hoạt động của máy B về Master A và xác thực TCP hai chiều (`PING/PONG` + `REGISTER_ACK`).

- **Đưa toàn bộ Worker của máy hiện tại quay lại Master cục bộ (`localhost`)**:
  ```powershell
  .\scripts\connect-workers.ps1 -Local
  ```

- **Tắt sạch toàn bộ Master, Workers và Web UI trên máy hiện tại**:
  ```powershell
  .\scripts\stop-all.ps1
  ```

> Toàn bộ thao tác kéo/chuyển Worker hai chiều ở Bước 2 cũng có sẵn ngay trong giao diện Web tại tab **2. Quản lý Master–Worker → Kết nối Cụm 2 Máy 1 Lượt (Hai Chiều A ↔ B)**.

### Cách khởi động thủ công từng terminal (nếu cần debug riêng từng tiến trình)

**A — Master** (terminal 1):

```powershell
.\scripts\start-lan-master.ps1 -Port 5000 -BindAddress 0.0.0.0 -Policy ROUND_ROBIN
```

*(Mặc định có thể dùng `RESOURCE_AWARE`, nhưng nếu máy demo đang sử dụng > 90% RAM, nên dùng `-Policy ROUND_ROBIN` hoặc `LEAST_LOADED` để tránh chặn cấp phát tác vụ do `RAM_HIGH`).*

**A — ba Worker của máy A** (terminal 2):

```powershell
.\scripts\start-lan-workers.ps1 -MasterAddress '<IP_A_RADMIN>' -WorkerAddress '<IP_A_RADMIN>' -MachineId demo-a -MachineName 'Laptop A' -Count 3 -StartPort 5101
```

**B — ba Worker của máy B**:

```powershell
.\scripts\start-lan-workers.ps1 -MasterAddress '<IP_A_RADMIN>' -WorkerAddress '<IP_B_RADMIN>' -MachineId demo-b -MachineName 'Laptop B' -Count 3 -StartPort 5101
```

*(Tùy chọn: thêm `-StartPaused` nếu muốn Worker máy B đăng ký sẵn ở trạng thái **Tạm dừng / Warm Standby** để chủ động bấm bật từ Web UI khi demo).*

WorkerAddress phải là IP đang có trên chính laptop chạy Worker. `MachineId` A/B phải khác nhau; script tự tạo các `workerId` khác nhau từ MachineId. Tăng `Count` nếu muốn nhiều Worker logic, nhưng nhiều Worker trên một laptop **không tạo thêm CPU hoặc RAM**. `HostParallelism` là giới hạn tính toán chung của laptop.

## 5. Mở giao diện chung trên cả hai máy

Khi dùng `.\scripts\run-all.ps1`, Web UI đã được tự động bật sẵn ở `0.0.0.0:5173` và tự mở `http://localhost:5173` trên máy hiện tại. (Nếu chạy thủ công, dùng `.\scripts\start-ui.ps1 -HostAddress 0.0.0.0 -Port 5173`).

Trên máy A, có thể dùng trực tiếp `http://localhost:5173` hoặc `http://<IP_A_RADMIN>:5173`. Trên trình duyệt của máy B để xem cùng cụm với Master A, mở:

```text
http://<IP_A_RADMIN>:5173
```

Không mở `localhost:5173` trên B: `localhost` của B trỏ về chính B. Giao diện tự dùng hostname/IP trên URL để gọi API của Master A ở cổng `8080`. Hai người dùng thấy cùng snapshot, danh sách job và trạng thái Worker; cập nhật xuất hiện theo chu kỳ làm mới giao diện.

Trong giao diện Web (gồm 4 tab: **1. Giải bài toán**, **2. Quản lý Master–Worker**, **3. Benchmark (1 vs N)**, **4. Job, Kết quả & Failover**):

- Ở tab **Quản lý Master–Worker**:
  - Tổng Worker bằng tổng số đã đăng ký từ A và B; mỗi laptop có nhóm riêng theo `MachineId`.
  - Bấm biểu tượng bút chì để đổi tên hiển thị (`displayName`). Tên mới được lưu bền vững và đồng bộ trên cả 4 tab mà không làm gián đoạn kết nối hay mất `workerId`.
  - Bấm **Tạm dừng** / **Bật lại** trên từng Worker `Online`, hoặc dùng thanh điều phối hàng loạt (**Bật tất cả Worker đang tạm dừng**, **Giữ đã chọn & Tạm dừng còn lại**).
  - Có thể khởi động/dừng thêm Worker cục bộ trên máy Master A ngay từ giao diện (mặc định dùng cổng từ `5201`).
  - Có thể đổi chính sách lập lịch, gửi job (lên tới `50.000.000` phần tử) và theo dõi cùng trạng thái Master từ cả hai trình duyệt.

## 6. Chẩn đoán và tiêu chí nghiệm thu

Trên A, lấy snapshot và kiểm tra cổng/Worker:

```powershell
.\scripts\diagnose-lan.ps1 -MasterAddress '<IP_A_RADMIN>' -MasterPort 5000 -HttpPort 8080
```

Để gửi phép nhân kiểm tra và xác nhận kết quả:

```powershell
.\scripts\diagnose-lan.ps1 -MasterAddress '<IP_A_RADMIN>' -MasterPort 5000 -HttpPort 8080 -TestMatrix -MatrixSize 8
```

Demo nhiều máy được nghiệm thu khi đồng thời đạt các điểm sau:

1. A và B thấy nhau trong Radmin và kiểm tra TCP hai chiều thành công.
2. Master A báo đủ đăng ký; snapshot có cả `demo-a` và `demo-b`, tổng Worker bằng tổng Worker đăng ký ở hai máy.
3. Cả hai trình duyệt truy cập được cùng UI/API bằng IP Radmin A.
4. Đổi tên một Worker từ A hoặc B và thấy tên mới trên cả hai giao diện, ID không đổi.
5. Tạm dừng một Worker trên B từ giao diện A; Worker vẫn online nhưng bị tạm dừng. Bật lại từ giao diện B và thấy A cập nhật.
6. Job kiểm tra trả kết quả đúng; snapshot hoặc tiến độ cho thấy Worker từ A và B đã hoàn thành tác vụ.

Nếu kết nối lỗi: kiểm tra Radmin ping trước, sau đó IP adapter, TCP, Windows Firewall, `MasterAddress`, `WorkerAddress`, cùng JAR và `MachineId` duy nhất. Nếu API hoạt động nhưng UI báo mất Master, xác nhận đã mở UI bằng IP Radmin A (không phải localhost trên B), Master API nghe ở `8080` và script UI đang dùng `--host 0.0.0.0`.

Ứng dụng hiện không có tài khoản hay TLS. Chỉ chia sẻ mạng Radmin với người tin cậy và giới hạn firewall theo đúng IP máy demo. Trạng thái kiểm thử thực tế nằm trong [TESTING.md](TESTING.md); mô phỏng hai địa chỉ trên một máy không thay thế nghiệm thu vật lý A↔B.
