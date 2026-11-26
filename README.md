# Hệ Thống Tính Toán Phân Tán & Cân Bằng Tải (Master - Worker Architecture)

Chạy **50 Worker trên A + 50 Worker trên B** qua LAN/hotspot: xem [LAN-CLUSTER.md](LAN-CLUSTER.md). Bản hiện tại dùng giao thức 4, nhận diện từng laptop, phục hồi Job sau khi Master khởi động lại và giới hạn CPU chung cho mỗi máy. Chi tiết mốc P0–P4: [RELIABILITY-RUNBOOK.md](RELIABILITY-RUNBOOK.md).

Hệ thống tính toán phân tán (Distributed Computing) và cân bằng tải công việc (Load Balancing) theo kiến trúc **Master - Worker** được phát triển bằng **Java 21+**.

Hệ thống sử dụng mô hình đa cổng (Multi-port Local Nodes) với **1 Master** và **3 Workers**:
- **Master Node**: Lắng nghe tại `127.0.0.1:50`
- **Worker 01 (Client 01)**: Lắng nghe tại `127.0.0.1:51`
- **Worker 02 (Client 02)**: Lắng nghe tại `127.0.0.1:52`
- **Worker 03 (Client 03)**: Lắng nghe tại `127.0.0.1:53`

---

## 1. Sơ Đồ Kiến Trúc Hệ Thống (Topology & Data Flow)

```mermaid
graph TD
    Client["Client / User Console"] -->|Gửi yêu cầu Job| Master["Master Node (127.0.0.1:50)"]
    
    subgraph Master Server Components
        TS["Task Splitter (Chia nhỏ tác vụ)"]
        TQ["Task Queue (Hàng đợi công việc)"]
        LB["Load Balancer (Round Robin / Least Loaded)"]
        WR["Worker Registry & Heartbeat Monitor"]
        RA["Result Aggregator (Bộ tổng hợp kết quả)"]
    end
    
    Master --> TS
    TS --> TQ
    TQ --> LB
    WR -.->|Cập nhật trạng thái tải & sức khỏe| LB
    
    LB -->|TCP Socket JSON: Task 1| W1["Worker 01 (127.0.0.1:51)"]
    LB -->|TCP Socket JSON: Task 2| W2["Worker 02 (127.0.0.1:52)"]
    LB -->|TCP Socket JSON: Task 3| W3["Worker 03 (127.0.0.1:53)"]
    
    W1 -->|Kết quả Task 1| RA
    W2 -->|Kết quả Task 2| RA
    W3 -->|Kết quả Task 3| RA
    
    RA -->|Kết quả tổng hợp cuối cùng| Master
    Master -->|Trả về kết quả| Client
```

---

## 2. Các Bài Toán & Thuật Toán Tính Toán Song Song Đã Hiện Thực

### A. Ví dụ khởi đầu (Arithmetic Expression DAG)
- **Bài toán**: Tính biểu thức song song $(1 + 2) + (3 \times 2)$.
- **Phân chia**:
  - `Task 1` ("1+2") được gửi tới `Worker 01` (Port 51) $\rightarrow$ Trả về `3`.
  - `Task 2` ("3*2") được gửi tới `Worker 02` (Port 52) $\rightarrow$ Trả về `6`.
- **Tổng hợp**: Master tổng hợp $3 + 6 = \mathbf{9}$.

### B. Tính toán Ma trận Phân tán (Distributed Matrix Engine)
- **Cộng & Trừ ma trận ($A \pm B$)**: Phân chia theo dải dòng (Row Striping). Mỗi Worker nhận $\frac{Rows}{K}$ dòng tương ứng của $A$ và $B$, tính tổng/hiệu cục bộ và gửi về lát cắt dòng. Master ghép nối các lát cắt thành ma trận hoàn chỉnh.
- **Nhân 2 ma trận ($A \times B$)**: Chia ma trận $A$ thành các khối dòng. Mỗi Worker nhận khối dòng của $A$ và toàn bộ $B$, tính toán khối dòng tương ứng của ma trận tích $C = A_{slice} \times B$.
- **Chia lấy dư ($A \pmod B$)**: Chia dải dòng, tính $A_{slice}[i][j] \pmod{B_{slice}[i][j]}$ phân tán trên các Worker.
- **Nhân ma trận với số vô hướng ($k \cdot A$)**: Phân chia $A$ theo khối dòng. Mỗi Worker nhân các phần tử trong khối dòng với hệ số vô hướng $k$.
- **Chuyển vị ma trận ($A^T$)**: Phân chia $A$ theo dải dòng. Mỗi Worker chuyển vị cục bộ khối dòng của mình, Master tổng hợp các khối cột tương ứng thành ma trận chuyển vị hoàn chỉnh $[C \times R]$.
- **Nghịch đảo ma trận ($A^{-1}$)**: Áp dụng phương pháp khử Gauss-Jordan trên ma trận mở rộng $[A^T \mid I_{slice}]$. Mỗi Worker giải hệ phương trình tìm dải dòng tương ứng của $A^{-1}$, Master ghép nối thành ma trận nghịch đảo. Tự động kiểm tra tính khả nghịch (báo lỗi nếu ma trận suy biến).
- **Định thức ma trận ($\det(A)$)**: Khai triển Laplace song song theo hàng đầu tiên. Master chia các cột cofactor cho các Worker tính định thức định thức con (minors) bằng phép khử Gauss, sau đó tổng hợp thành định thức cuối cùng.
- **Hạng ma trận ($\operatorname{rank}(A)$)**: Mỗi Worker rút gọn dải dòng được giao thành cơ sở dòng cục bộ (row basis) theo dạng bậc thang. Master gom các cơ sở dòng cục bộ và tính hạng toàn cục.
- **Nhân chuỗi ma trận ($A \times B \times C$)**: Multi-stage distributed pipeline: Tích $T = A \times B$ được tính phân tán trên các Worker, sau đó kết quả $T$ tiếp tục được nhân phân tán với $C$.
- **Benchmark so sánh hiệu năng**: Tự động so sánh thời gian thực thi giữa **Đơn luồng (Single Thread)** và **Phân tán (Distributed Master-Workers)**, tính toán **Hệ số tăng tốc (Speedup factor)**.

### C. Đồ thị phân tán: Tìm đường đi ngắn nhất (All-Pairs Shortest Path)
- Thuật toán **Parallel Multi-source Dijkstra**: Tập hợp đỉnh nguồn $V = \{0, 1, \dots, N-1\}$ được chia đều cho 3 Workers. Mỗi Worker tính toán đường đi ngắn nhất từ nhóm đỉnh nguồn được giao đến tất cả các đỉnh trong đồ thị. Master tổng hợp thành ma trận khoảng cách toàn thể.

---

## 3. Các Cơ Chế Cốt Lõi

### A. Cân bằng tải (Load Balancing)
1. **Round Robin**: Phân phối tuần tự xoay vòng lần lượt giữa các Worker đang hoạt động.
2. **Least Loaded**: Master theo dõi số lượng tác vụ đang xử lý (`activeTasks`) của từng Worker và ưu tiên giao việc cho node đang có ít tải nhất.

### B. Giám sát nhịp tim & Chịu lỗi (Heartbeat & Fault Tolerance)
- Worker gửi nhịp tim `HEARTBEAT` định kỳ mỗi 3 giây về Master.
- Master phát hiện Worker ngắt kết nối nếu không nhận được Heartbeat quá 9 giây, tự động chuyển trạng thái Worker thành `OFFLINE`.
- **Tự động phục hồi (Failover)**: Khi Worker bị ngắt kết nối, các tác vụ dở dang của nó sẽ được Master tự động thu hồi (re-queue) và chuyển giao cho Worker còn sống khác mà không làm gián đoạn bài toán tổng thể.

### C. Phân chia Tác vụ Tối ưu có Cận trên & Truyền Descriptor gọn (Anti-Bottleneck)
- **Không chia dàn trải theo số Worker logic**: `AdaptivePartitionPlanner` tự động tính số tác vụ vừa phải dựa trên số luồng tính toán thực (`effectiveParallelism`), số máy hoạt động và độ phức tạp từng phép toán (trần tự động: `x` tối đa 24, `+`/`-`/`%`/`scalar`/`t` tối đa 20, `inv` tối đa 16, `det` tối đa 24, `rank` tối đa 12, `graph` tối đa 16; giới hạn thủ công tối đa 128).
- **Zero-Copy Exact Generator (`>= 256×256`)**: Với ma trận lớn sinh từ bộ sinh xác định, Master không cấp phát hay tuần tự hóa hàng trăm MB ma trận đầu vào mà chỉ gửi descriptor gọn (~300 bytes/task); Worker tự sinh chính xác lát cắt được giao (có cache ma trận dùng chung theo `SoftReference`) và Master gộp song song các lát cắt kết quả mà không khóa luồng điều phối khi ghi đĩa.

---

## 4. Hướng Dẫn Biên Dịch & Chạy Hệ Thống

### Yêu cầu môi trường
- Java JDK 21+ (Đã kiểm tra tương thích hoàn toàn trên JDK 25)
- Apache Maven 3.8+

### Biên dịch dự án
```powershell
mvn clean package
```

### Cách 1 (Khuyên dùng): Khởi động trọn gói trong 1 PowerShell (hoạt động trên cả máy A và máy B)

Không cần mở nhiều cửa sổ PowerShell thủ công cho Master, Worker và Web UI nữa. Trên **cả máy A và máy B**, chỉ cần chạy **1 câu lệnh duy nhất trong 1 PowerShell**:

```powershell
.\scripts\run-all.ps1
```

Lệnh này tự động:
1. Khởi động **Master Server** ở chế độ nền (`TCP :5000`, `REST API :8080`, bind `0.0.0.0`, chính sách mặc định `ROUND_ROBIN`).
2. Khởi động cụm **Workers cục bộ** của chính máy đó (mặc định `3` Worker, cổng `5101–5103`, `machineId` tự động tách biệt theo từng máy) và đợi đăng ký xong (`REGISTERED`).
3. Khởi động **Web UI** (`http://localhost:5173`, bind `0.0.0.0`) và **tự động mở thẳng trình duyệt vào `http://localhost:5173`** để chạy demo ngay trên localhost.

Tùy chỉnh nhanh (nếu cần):
```powershell
# Khởi động với 10 Workers hoặc build lại JAR trước khi chạy
.\scripts\run-all.ps1 -WorkerCount 10
.\scripts\run-all.ps1 -Build
```

### Kết nối 1 lượt toàn bộ Worker giữa máy A và máy B (hai chiều) bằng 1 câu lệnh

Sau khi cả máy A và máy B đều đã chạy `.\scripts\run-all.ps1` (và đã nối cùng mạng Radmin VPN / LAN):

- **Chiều máy B → Master máy A** (chạy trên **máy B** để nối 1 lượt toàn bộ Worker đang hoạt động của B vào Master A):
  ```powershell
  .\scripts\connect-workers.ps1 -ToMaster <IP_MAY_A>
  ```
  *(Thêm `-OpenUI` nếu muốn tự mở luôn giao diện chung `http://<IP_MAY_A>:5173` trên máy B).*

- **Chiều ngược lại: từ Master A → các Worker ở máy B** (chạy trên **máy A** để Master A chủ động kéo 1 lượt toàn bộ Worker đang hoạt động của máy B về cụm A):
  ```powershell
  .\scripts\connect-workers.ps1 -FromPeer <IP_MAY_B>
  ```

- **Đảo vai trò (Master B ↔ Worker máy A)** dùng cùng cú pháp tương ứng trên hai máy, hoặc đưa toàn bộ Worker của máy hiện tại quay lại Master cục bộ (`localhost`):
  ```powershell
  .\scripts\connect-workers.ps1 -Local
  ```

> Bạn cũng có thể thao tác hai chiều A ↔ B bằng **1 cú click** ngay trong Web UI tại tab **2. Quản lý Master–Worker → Kết nối Cụm 2 Máy 1 Lượt**.

### Dừng toàn bộ hệ thống (Master, Workers & Web UI)
```powershell
.\scripts\stop-all.ps1
```

### Mở Firewall 2 chiều nhanh (chạy 1 lần bằng PowerShell Admin trên A và B nếu chạy 2 máy)
```powershell
.\scripts\setup-lan-firewall.ps1 -PeerAddress '<IP_MAY_DOI_TAC>'
```

### Cách 2 (Nâng cao / Thủ công): Chạy demo console hoặc từng thành phần riêng biệt
Chạy kịch bản kiểm thử tự động trên console:
```powershell
.\scripts\run-demo.ps1
```
Hoặc chạy toàn bộ bài test Maven:
```powershell
mvn test
```

Để chạy thủ công từng terminal riêng biệt (Master / Workers / UI), xem chi tiết trong [LAN.md](LAN.md).

---

## 4. Giao Diện Trực Quan Hóa Web UI (ReactJS + Vite)

Dự án cung cấp giao diện Web trực quan hóa hoàn chỉnh tại thư mục `frontend/` kết nối với Master Server qua REST API (`http://localhost:8080/api`):
- **Phòng thí nghiệm Ma trận (Matrix Computation Lab)**:
  - Chọn kích thước $r_A \times c_A$ và $r_B \times c_B$ trực quan với tính năng kiểm tra tính tương thích kích thước thời gian thực.
  - Hỗ trợ đầy đủ 9 phép toán ma trận:
    - Nhị phân: Cộng (`+`), Trừ (`-`), Nhân (`x`), Chia lấy dư (`%`).
    - Nhân vô hướng: Hệ số $k$ nhân ma trận (`k · A`).
    - Đơn phân: Chuyển vị (`Aᵀ`), Nghịch đảo (`A⁻¹`), Định thức (`det(A)`), Hạng ma trận (`rank(A)`).
  - Lưới nhập ma trận tương tác (Interactive Grid) kèm công cụ sinh số ngẫu nhiên hoặc điền 0.
  - Đo đạc và hiển thị trực quan so sánh thời gian tính toán phân tán vs tuần tự (Speedup factor).
- **Giám sát Cụm Workers (Cluster Topology Monitor)**:
  - Hiển thị trực quan toàn bộ 50 Workers với thanh tải CPU %, RAM %, JVM Heap % và tiến độ tác vụ.
  - Chuyển đổi chính sách cân bằng tải (`ROUND_ROBIN`, `LEAST_LOADED`, `RESOURCE_AWARE`).
  - Nút Bật/Tạm dừng từng Worker phục vụ mô phỏng khả năng tự phục hồi khi node gặp sự cố (Fault Tolerance).
- **Ví dụ khởi đầu (Starter Expression Demo)**:
  - Mô phỏng trực quan Master chia các biểu thức $(1+2) + (3 \times 2) = 9$ cho các Worker và tổng hợp kết quả.

---

## Chạy trên hai laptop và điều phối CPU/RAM

Xem [hướng dẫn LAN](LAN.md) để chạy Master trên laptop A, Worker trên A/B, cấu hình firewall, kiểm tra kết nối và nghiệm thu. Bản LAN dùng giao thức v2, cần cùng JAR trên cả hai máy. Tài liệu demo localhost phía trên mô tả cấu hình cũ; hàng đợi và cơ chế xác nhận/phục hồi mới được mô tả trong LAN.md.
