#!/usr/bin/python3 -I
"""GTK catalogue of optional packages, with APT transactions in a visible XTerm."""
import subprocess
import sys


# Exact Debian package names. Search text only filters these rows.
CATALOGUE = {
    'firefox-esr': ('Firefox ESR', '浏览器', 'Fx', 'orange'),
    'geany': ('Geany', '代码编辑与构建', 'Ge', 'mint'),
    'libreoffice-writer': ('LibreOffice Writer', '文档编辑', 'W', 'blue'),
    'libreoffice-calc': ('LibreOffice Calc', '电子表格', 'C', 'mint'),
    'libreoffice-impress': ('LibreOffice Impress', '演示文稿', 'I', 'orange'),
    'atril': ('Atril', 'PDF 阅读', 'Aa', 'red'),
    'gimp': ('GIMP', '照片与图像处理', 'Gi', 'purple'),
    'inkscape': ('Inkscape', '矢量绘图', 'In', 'blue'),
    'krita': ('Krita', '数字绘画', 'Kr', 'red'),
    'meld': ('Meld', '文件和目录对比', 'Me', 'mint'),
    'gitg': ('gitg', 'Git 版本管理', 'Git', 'orange'),
    'sqlitebrowser': ('DB Browser for SQLite', '数据库管理', 'DB', 'purple'),
    'baobab': ('Baobab', '磁盘用量分析', 'Ba', 'blue'),
}

LABELS = {'install': '安装', 'remove': '移除'}
PROGRAM = '/usr/local/bin/cordi-software'


def packages_installed():
    listing = subprocess.check_output(
        ['/usr/bin/dpkg-query', '-W', r'-f=${Package}\t${db:Status-Status}\n'],
        timeout=20, text=True,
    )
    return {line.split('\t')[0] for line in listing.splitlines() if line.endswith('\tinstalled')}


def transaction(action, package):
    if package not in CATALOGUE or action not in LABELS:
        raise ValueError('未识别的软件或操作')
    if action == 'remove':
        # dpkg refuses if another package needs this one. No autoremove.
        return [['/usr/bin/sudo', '-n', '/usr/bin/dpkg', '--remove', package]]
    apt = ['/usr/bin/sudo', '-n', '/usr/bin/apt-get']
    return [
        apt + ['-o', 'APT::Update::Error-Mode=any', 'update'],
        apt + ['--no-install-recommends', '--no-remove', 'install', package],
    ]


def run_transaction(action, package):
    commands = transaction(action, package)
    if not sys.stdin.isatty() or not sys.stdout.isatty():
        return 2
    print(f'\n  Debian   /   {LABELS[action]} {package}\n', flush=True)
    if action == 'install':
        print('正在更新 Debian 索引。若 APT 询问是否继续，请确认所需容量和依赖。', flush=True)
    success = False
    try:
        for command in commands:
            subprocess.run(command, check=True)
        success = (package in packages_installed()) == (action == 'install')
    except (OSError, subprocess.SubprocessError) as error:
        print(f'\n操作未完成 · {error}', file=sys.stderr)
    print('\n操作完成' if success else '\n未能完成，请查看上方的详细原因。')
    input('按回车返回软件中心 ')
    return 0 if success else 1


def visible(package, search, only_installed, installed):
    if only_installed and package not in installed:
        return False
    title, description, _, _ = CATALOGUE[package]
    return search.strip().casefold() in f'{package} {title} {description}'.casefold()


STYLE = b"""
window { background: #122127; color: #e3f0ef; }
#heading { font-size: 20px; font-weight: bold; }
#count { color: #8ae4c6; font-size: 14px; }
#notice, #hint { color: #b1c6cb; font-size: 13px; }
#title { color: #e6f0f0; font-size: 16px; font-weight: bold; }
#list { background: #182c32; border-radius: 10px; }
#list > box { border-bottom: 1px solid #293e43; }
#list > box:last-child { border-bottom: none; }
entry, button { box-shadow: none; text-shadow: none; border-radius: 8px; }
entry { background: #0c191f; border: 1px solid #425c63; color: #f1f6f8; }
entry:focus { border-color: #89e5c7; }
button { background: #263c42; color: #e3f0ef; border: 1px solid #43585b; }
button:hover { background: #345158; }
button:checked { background: #315d54; color: #b7f8e5; border-color: #5cad98; }
button.install { color: #093b2f; background: #88e7c9; border-color: #88e7c9; }
button.install:hover { background: #b2f6df; }
button.remove { color: #ffbeac; }
button:disabled { opacity: .52; }
.badge { font-size: 17px; font-weight: bold; border-radius: 11px; }
.orange { color: #ffc084; background: #573929; }
.mint { color: #90e8c9; background: #1e4e47; }
.blue { color: #9ad4ff; background: #1d435d; }
.red { color: #ffb1af; background: #56353c; }
.purple { color: #d0b9ff; background: #403956; }
"""


def show():
    import gi
    gi.require_version('Gtk', '3.0')
    gi.require_version('Gdk', '3.0')
    from gi.repository import Gdk, GLib, Gtk

    GLib.set_prgname('cordi-software')
    GLib.set_application_name('软件中心')
    Gdk.set_program_class('CordiSoftware')
    css = Gtk.CssProvider()
    css.load_from_data(STYLE)
    Gtk.StyleContext.add_provider_for_screen(
        Gdk.Screen.get_default(), css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

    window = Gtk.Window(title='软件中心', icon_name='system-software-install')
    window.set_default_size(630, 470)
    window.set_position(Gtk.WindowPosition.CENTER)
    window.connect('destroy', Gtk.main_quit)
    content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin=16)
    window.add(content)

    def label(text, name, xalign=0):
        widget = Gtk.Label(label=text, xalign=xalign)
        widget.set_name(name)
        return widget

    header = Gtk.Box(spacing=12)
    header.pack_start(label('Debian 应用', 'heading'), True, True, 0)
    count = label('', 'count', 1)
    header.pack_end(count, False, False, 0)
    content.pack_start(header, False, False, 0)

    tools = Gtk.Box(spacing=10)
    search = Gtk.SearchEntry(placeholder_text='搜索精选软件、包名或用途')
    search.set_size_request(180, 40)
    tools.pack_start(search, True, True, 0)
    selected = Gtk.ToggleButton(label='仅已安装')
    tools.pack_end(selected, False, False, 0)
    content.pack_start(tools, False, False, 0)

    scroller = Gtk.ScrolledWindow()
    scroller.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
    rows = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
    rows.set_name('list')
    scroller.add(rows)
    content.pack_start(scroller, True, True, 0)
    message = label('', 'notice')
    message.set_line_wrap(True)
    content.pack_end(message, False, False, 0)
    ready = '在「应用程序查找器」打开已装应用。更多软件可在终端用 apt 安装。'

    installed = set()
    entries = {}

    def filter_list(*_):
        total = 0
        for package, (row, _) in entries.items():
            match = visible(package, search.get_text(), selected.get_active(), installed)
            row.set_visible(match)
            total += match
        count.set_text(f'{total} 款' if total else '没有匹配的软件')

    def refresh():
        try:
            known = packages_installed()
        except (OSError, subprocess.SubprocessError) as error:
            rows.set_sensitive(False)
            message.set_text(f'无法读取软件状态，请重新打开软件中心。{error}')
            return
        installed.clear()
        installed.update(known)
        for package, (_, button) in entries.items():
            present = package in installed
            style = button.get_style_context()
            style.remove_class('install' if present else 'remove')
            style.add_class('remove' if present else 'install')
            button.set_label('移除' if present else '安装')
        filter_list()
        rows.set_sensitive(True)
        message.set_text(ready)

    def apply(_, package):
        action = 'remove' if package in installed else 'install'
        title = CATALOGUE[package][0]
        dialog = Gtk.MessageDialog(
            transient_for=window, modal=True, message_type=Gtk.MessageType.QUESTION,
            text=f'{LABELS[action]} {title}？')
        explain = ('将通过手机网络更新索引并下载软件和依赖。请为虚拟磁盘和手机保留空间。'
                   if action == 'install' else
                   '请先保存文件并退出应用。只请求移除这个软件包，保留依赖。')
        dialog.format_secondary_text(f'Debian 软件包  {package}\n\n{explain}\n\n进度会显示在新终端中，请勿中途关机。')
        dialog.add_button('取消', Gtk.ResponseType.CANCEL)
        dialog.add_button(LABELS[action], Gtk.ResponseType.OK)
        dialog.set_default_response(Gtk.ResponseType.CANCEL)
        accepted = dialog.run() == Gtk.ResponseType.OK
        dialog.destroy()
        if not accepted:
            return
        try:
            process = subprocess.Popen([
                '/usr/bin/xterm', '-geometry', '72x22', '-fs', '11',
                '-title', f'Debian · {package}', '-e', PROGRAM, '--transaction', action, package,
            ])
        except OSError as error:
            message.set_text(f'无法打开终端 · {error}')
            return
        rows.set_sensitive(False)
        message.set_text(f'正在{LABELS[action]} {title}，请在新终端中查看。')

        def check():
            if process.poll() is None:
                return True
            refresh()
            if (package in installed) != (action == 'install'):
                message.set_text(f'{title} 的安装状态未更改，请检查网络、剩余空间或依赖。')
            return False

        GLib.timeout_add(450, check)

    for package, (title, description, short, colour) in CATALOGUE.items():
        row = Gtk.Box(spacing=12)
        icon = label(short, 'icon', .5)
        icon.get_style_context().add_class('badge')
        icon.get_style_context().add_class(colour)
        icon.set_size_request(42, 42)
        icon.set_margin_start(12)
        icon.set_margin_top(10)
        icon.set_margin_bottom(10)
        row.pack_start(icon, False, False, 0)
        names = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=3, valign=Gtk.Align.CENTER)
        names.pack_start(label(title, 'title'), False, False, 0)
        names.pack_start(label(f'{description}   ·   {package}', 'hint'), False, False, 0)
        row.pack_start(names, True, True, 0)
        button = Gtk.Button(valign=Gtk.Align.CENTER, margin_end=12)
        button.set_size_request(82, 38)
        button.connect('clicked', apply, package)
        row.pack_end(button, False, False, 0)
        rows.pack_start(row, False, False, 0)
        entries[package] = row, button

    search.connect('search-changed', filter_list)
    selected.connect('toggled', filter_list)
    window.show_all()
    search.grab_focus()
    refresh()
    Gtk.main()


if __name__ == '__main__':
    if len(sys.argv) == 1:
        show()
    elif len(sys.argv) == 4 and sys.argv[1] == '--transaction':
        sys.exit(run_transaction(sys.argv[2], sys.argv[3]))
    else:
        sys.exit(2)
