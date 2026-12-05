# Dữ liệu kiến thức AI

Thư mục này lưu bộ dữ liệu đã đối chiếu với PostgreSQL local ngày 05/12/2026. Mỗi lĩnh vực giữ định danh release và ngân hàng trong payload và manifest. Thư mục theo nghiệp vụ để nhóm tìm dữ liệu theo đường dẫn ổn định.

## Cấu trúc

| Đường dẫn | Vai trò |
|---|---|
| theory/reviewed-payload.json | Dữ liệu đã duyệt: 35 kỹ năng, 600 mapping, ngân hàng dts-2026-600-v1. |
| theory/manifest.json | Đối chiếu dữ liệu lý thuyết với ngân hàng nguồn. |
| theory/reviewed-receipt.json | Biên nhận lịch sử của lần duyệt lý thuyết. |
| simulation/reviewed-payload.json | Dữ liệu đã duyệt: 9 kỹ năng, 120 mapping, ngân hàng dts-simulation-120-card01-v1. |
| simulation/manifest.json | Đối chiếu catalog, hash và phiên bản chấm mô phỏng. |
| simulation/reviewed-receipt.json | Biên nhận lịch sử của lần duyệt mô phỏng. |
| policies/active-local-policies.json | Tham chiếu 7 policy ACTIVE đã kiểm tra checksum trên local. |

Cả hai release đều PUBLISHED ở revision 2 trên local. Payload ghi revision 1 vì đi vào bước review, còn biên nhận lịch sử ghi revision 2. Có 5 file đầu vào dữ liệu hoặc xác minh nguồn, 2 file biên nhận và README này. Các file proof mà ứng dụng đọc từ src/main/resources/knowledge là một phần của build AI và phải khớp với manifest.

## Sử dụng khi triển khai

1. Chốt bản build AI và Practice, áp migration của từng dịch vụ trên staging, rồi kiểm tra nguồn Practice/Media. Manifest và proof đi cùng đúng phiên bản ngân hàng, catalog và cách chấm điểm.
2. Kiểm tra trạng thái DB đích theo release ID, bank/scoring và checksum. Tái sử dụng bản đã tồn tại nếu nội dung và phạm vi khớp. Khi có chênh lệch, đối chiếu với quản trị viên trước khi thay đổi.
3. Dùng tác vụ nạp được duyệt của môi trường đích để validate payload với manifest, nhập theo workflow duyệt và publish. Receipt lịch sử dùng để đối chiếu. Bước triển khai dùng receipt do tác vụ ở DB đích sinh ra. Nếu stage → review, phải giữ author và nội dung đầu vào tương thích; không ghép draft của bộ khác chỉ vì cùng release ID. UUID reviewer tham gia checksum nên thay người duyệt cần tạo lại receipt theo quy trình.
4. Rà 7 policy local: ASSESSMENT, RECOMMENDATION, REVIEW cho hai lĩnh vực và PLANNER dùng chung. Duyệt tham số cho đích rồi kích hoạt bằng quy trình của đội vận hành. Thông tin actor và mốc phê duyệt thuộc môi trường đích.
5. Chạy thử với tài khoản A1 và B, kiểm tra đọc hồ sơ/đề xuất, tạo kế hoạch, hoàn thành lượt luyện, đồng bộ kết quả và hiển thị lịch ôn.

Dữ liệu được quản lý trong repo cùng code. Source hiện có công cụ quản lý danh mục ở profile local. Cần xác nhận tác vụ được phép nạp trên build đích; commit các file dữ liệu không tự chạy migration hoặc nạp DB. Kho câu hỏi, catalog video, quyền media và đối soát nguồn nằm ở dịch vụ liên quan. Hồ sơ học viên và kết quả luyện không thuộc bộ dữ liệu này.
