"""Display a short-lived invitation without writing a QR file or logging it."""
import sys
import tkinter as tk

import qrcode


def display(text):
    code = qrcode.QRCode(border=4)
    code.add_data(text)
    matrix = code.get_matrix()
    root = tk.Tk()
    root.title("MacPilot P2P Lab 0.7")
    root.configure(bg="white")
    root.attributes("-topmost", True)
    root.resizable(False, False)
    tk.Label(root, text="首次配对  ·  安卓 Lab 扫码后点「连接 Mac」", font=("", 18, "bold"),
             bg="white", fg="#112135", pady=12).pack()
    step = min(9, (root.winfo_screenheight() - 180) // len(matrix))
    size = step * len(matrix)
    canvas = tk.Canvas(root, width=size, height=size, highlightthickness=0, bg="white")
    canvas.pack()
    for y, row in enumerate(matrix):
        for x, dark in enumerate(row):
            if dark:
                canvas.create_rectangle(x*step, y*step, (x+1)*step, (y+1)*step,
                                        fill="black", outline="")
    tk.Label(root, text="仅供本人配对  ·  5 分钟内有效  ·  关闭即可取消", fg="#374963",
             bg="white", pady=12).pack()
    root.after(300000, root.destroy)
    root.mainloop()


if __name__ == "__main__":
    display(sys.stdin.readline().strip())
